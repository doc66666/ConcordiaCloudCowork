use crate::{
    AppState, core,
    error::{AppError, Result, ok},
    model::*,
    store,
};
use axum::{
    Json,
    extract::{Path, Query, State},
    http::HeaderMap,
};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use uuid::Uuid;

#[derive(Deserialize)]
pub struct Page {
    #[serde(default)]
    offset: i64,
}
pub async fn conversations(
    State(s): State<AppState>,
    headers: HeaderMap,
    Query(p): Query<Page>,
) -> Result<Json<Value>> {
    if p.offset < 0 || p.offset > 10000 {
        return Err(AppError::invalid());
    }
    let user = positive_id(&core::context(&s, &headers, None, None).await?.user_id)?;
    let rows: Vec<Conversation> = sqlx::query_as("SELECT * FROM chat_conversation WHERE user_low=$1 OR user_high=$1 ORDER BY updated_at DESC,id LIMIT 50 OFFSET $2")
        .bind(user).bind(p.offset).fetch_all(&s.pool).await?;
    let mut views = rows.iter().map(|c| c.view(user)).collect::<Vec<_>>();
    let people = core::profiles(
        &s,
        &headers,
        views
            .iter()
            .filter_map(|v| v["peerId"].as_str()?.parse().ok())
            .collect(),
    )
    .await?;
    for view in &mut views {
        view["peer"] = people
            .get(view["peerId"].as_str().unwrap_or(""))
            .cloned()
            .unwrap_or(Value::Null);
    }
    Ok(ok(views))
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct DirectRequest {
    email: String,
}
pub async fn direct(
    State(s): State<AppState>,
    headers: HeaderMap,
    Json(r): Json<DirectRequest>,
) -> Result<Json<Value>> {
    if r.email.len() > 254 || r.email.trim().is_empty() {
        return Err(AppError::invalid());
    }
    let context = core::context(&s, &headers, None, Some(&r.email)).await?;
    let user = positive_id(&context.user_id)?;
    let peer = positive_id(&context.peer_id.ok_or_else(AppError::denied)?)?;
    if user == peer {
        return Err(AppError::invalid());
    }
    let mut tx = s.pool.begin().await?;
    let chat = store::direct(&mut tx, user, peer).await?;
    tx.commit().await?;
    let mut view = chat.view(user);
    view["peer"] = core::profiles(&s, &headers, vec![peer])
        .await?
        .remove(&peer.to_string())
        .unwrap_or(Value::Null);
    Ok(ok(view))
}
pub async fn workspace(
    State(s): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    if id <= 0 {
        return Err(AppError::invalid());
    }
    let user = positive_id(&core::context(&s, &headers, Some(id), None).await?.user_id)?;
    let row: Conversation = sqlx::query_as("INSERT INTO chat_conversation(id,kind,workspace_id) VALUES($1,'WORKSPACE',$2) ON CONFLICT(workspace_id) DO UPDATE SET workspace_id=EXCLUDED.workspace_id RETURNING *")
        .bind(Uuid::new_v4()).bind(id).fetch_one(&s.pool).await?;
    Ok(ok(row.view(user)))
}
async fn authorize(s: &AppState, headers: &HeaderMap, id: Uuid) -> Result<i64> {
    let chat = store::get(&s.pool, id).await?;
    let user = positive_id(
        &core::context(s, headers, chat.workspace_id, None)
            .await?
            .user_id,
    )?;
    if chat.kind == "DIRECT" && chat.user_low != Some(user) && chat.user_high != Some(user) {
        return Err(AppError::denied());
    }
    Ok(user)
}
#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct History {
    after_seq: Option<i64>,
    before_seq: Option<i64>,
}
pub async fn messages(
    State(s): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<Uuid>,
    Query(q): Query<History>,
) -> Result<Json<Value>> {
    if q.after_seq.is_some() && q.before_seq.is_some()
        || q.after_seq.is_some_and(|v| v < 0)
        || q.before_seq.is_some_and(|v| v <= 0)
    {
        return Err(AppError::invalid());
    }
    authorize(&s, &headers, id).await?;
    let (predicate, order, cursor) = match (q.after_seq, q.before_seq) {
        (Some(v), _) => ("seq > $2", "ASC", v),
        (_, Some(v)) => ("seq < $2", "DESC", v),
        _ => ("seq > $2", "DESC", 0),
    };
    let mut rows: Vec<Message> = sqlx::query_as(&format!("SELECT {} FROM chat_message WHERE conversation_id=$1 AND {predicate} ORDER BY seq {order} LIMIT 50", store::MESSAGE_COLUMNS))
        .bind(id).bind(cursor).fetch_all(&s.pool).await?;
    if order == "DESC" {
        rows.reverse();
    }
    let people = core::profiles(
        &s,
        &headers,
        rows.iter()
            .filter_map(|m| m.sender_id.parse().ok())
            .collect(),
    )
    .await?;
    let views = rows
        .into_iter()
        .map(|m| {
            let author = people.get(&m.sender_id).cloned().unwrap_or(Value::Null);
            let mut value = serde_json::to_value(m).expect("Message is JSON serializable");
            value["author"] = author;
            value
        })
        .collect::<Vec<_>>();
    Ok(ok(views))
}
pub async fn send(
    State(s): State<AppState>,
    headers: HeaderMap,
    Path(id): Path<Uuid>,
    Json(r): Json<SendText>,
) -> Result<Json<Value>> {
    let body = r.body()?;
    let user = authorize(&s, &headers, id).await?;
    let mut tx = s.pool.begin().await?;
    let message = store::append(&mut tx, id, user, r.client_message_id, body).await?;
    tx.commit().await?;
    Ok(ok(message))
}
pub async fn event(
    State(s): State<AppState>,
    headers: HeaderMap,
    Json(event): Json<InternalEvent>,
) -> Result<Json<Value>> {
    let supplied = headers
        .get("x-internal-chat-token")
        .map(|v| v.as_bytes())
        .unwrap_or_default();
    if !bool::from(Sha256::digest(supplied).ct_eq(&Sha256::digest(s.token.as_bytes()))) {
        return Err(AppError::denied());
    }
    event.validate()?;
    // Serialize the typed event, not the original JSON text: whitespace/key ordering is irrelevant.
    let hash = Sha256::digest(serde_json::to_vec(&event).map_err(|_| AppError::invalid())?);
    let mut tx = s.pool.begin().await?;
    let inserted = sqlx::query(
        "INSERT INTO chat_event_inbox(event_id,payload_hash) VALUES($1,$2) ON CONFLICT DO NOTHING",
    )
    .bind(event.id())
    .bind(hash.as_slice())
    .execute(&mut *tx)
    .await?
    .rows_affected();
    if inserted == 0 {
        let previous: Vec<u8> =
            sqlx::query_scalar("SELECT payload_hash FROM chat_event_inbox WHERE event_id=$1")
                .bind(event.id())
                .fetch_one(&mut *tx)
                .await?;
        if previous != hash.as_slice() {
            return Err(AppError::conflict());
        }
    } else {
        match &event {
            InternalEvent::Invitation(e) => {
                let (sender, recipient) = e.validate()?;
                let conversation = store::direct(&mut tx, sender, recipient).await?;
                // Business UUID is also the message idempotency key.
                store::append(&mut tx, conversation.id, sender, e.invitation_id, e.card()).await?;
            }
            InternalEvent::Recovery(e) => {
                let conversation: Conversation = sqlx::query_as("INSERT INTO chat_conversation(id,kind,workspace_id) VALUES($1,'WORKSPACE',$2) ON CONFLICT(workspace_id) DO UPDATE SET workspace_id=EXCLUDED.workspace_id RETURNING *")
                    .bind(Uuid::new_v4()).bind(positive_id(&e.workspace_id)?).fetch_one(&mut *tx).await?;
                store::append(&mut tx, conversation.id, 0, e.recovery_id, e.card()).await?;
            }
        }
    }
    tx.commit().await?;
    Ok(ok(json!({"accepted":true})))
}
