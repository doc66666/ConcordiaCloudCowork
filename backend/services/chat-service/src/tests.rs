use super::*;
use axum::{
    Json,
    extract::Query,
    http::{HeaderMap, StatusCode},
};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    sync::atomic::{AtomicBool, Ordering},
};
use uuid::Uuid;

const TOKEN: &str = "test-only-service-token-at-least-32-characters";

// Real Chat HTTP and PostgreSQL; Core is a controlled stub, NOT an end-to-end JWT test.
#[tokio::test]
#[ignore = "requires CHAT_TEST_DATABASE_URL ending in /concordia_chat_test"]
async fn postgres_http_contract() {
    let url = env::var("CHAT_TEST_DATABASE_URL").expect("CHAT_TEST_DATABASE_URL");
    assert!(
        url.ends_with("/concordia_chat_test"),
        "Dedicated test database only"
    );
    let admin = PgPoolOptions::new()
        .max_connections(1)
        .connect(&url)
        .await
        .unwrap();
    let schema = format!("chat_it_{}", Uuid::new_v4().simple());
    sqlx::query(&format!("CREATE SCHEMA {schema}"))
        .execute(&admin)
        .await
        .unwrap();
    let path = format!("SET search_path TO {schema}");
    let pool = PgPoolOptions::new()
        .max_connections(3)
        .after_connect(move |conn, _| {
            let path = path.clone();
            Box::pin(async move {
                sqlx::query(&path).execute(conn).await?;
                Ok(())
            })
        })
        .connect(&url)
        .await
        .unwrap();
    sqlx::raw_sql(include_str!("../migrations/0001_chat.sql"))
        .execute(&pool)
        .await
        .unwrap();
    sqlx::raw_sql(include_str!("../migrations/0002_recovery_card.sql"))
        .execute(&pool)
        .await
        .unwrap();

    let allowed = Arc::new(AtomicBool::new(true));
    let flag = allowed.clone();
    let core = Router::new().route(
        "/internal/v1/chat/context",
        get(
            move |headers: HeaderMap, Query(q): Query<HashMap<String, String>>| {
                let flag = flag.clone();
                async move {
                    if headers
                        .get("x-internal-chat-token")
                        .and_then(|v| v.to_str().ok())
                        != Some(TOKEN)
                    {
                        return (StatusCode::FORBIDDEN, Json(json!({})));
                    }
                    let user = match headers.get("authorization").and_then(|v| v.to_str().ok()) {
                        Some("Bearer user-1") => "1",
                        Some("Bearer user-2") => "2",
                        Some("Bearer user-3") => "3",
                        _ => return (StatusCode::UNAUTHORIZED, Json(json!({}))),
                    };
                    if q.contains_key("workspaceId") && !flag.load(Ordering::SeqCst) {
                        return (StatusCode::FORBIDDEN, Json(json!({})));
                    }
                    (
                        StatusCode::OK,
                        Json(json!({"code":"OK","data":{"userId":user,"peerId":"2"}})),
                    )
                }
            },
        ),
    );
    let core = core.route("/internal/v1/chat/profiles", get(|Query(q): Query<HashMap<String,String>>| async move {
        Json(json!({"code":"OK","data":q.get("ids").unwrap().split(',').map(|id|json!({"id":id,"displayName":format!("Person {id}"),"email":format!("p{id}@example.test")})).collect::<Vec<_>>()}))
    }));
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let core_url = format!("http://{}", listener.local_addr().unwrap());
    let core_task = tokio::spawn(async move {
        axum::serve(listener, core).await.unwrap();
    });
    let state = AppState {
        pool: pool.clone(),
        http: reqwest::Client::new(),
        core_url,
        token: TOKEN.into(),
        permits: Arc::new(Semaphore::new(8)),
    };
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let chat_task = tokio::spawn(async move {
        axum::serve(listener, app(state)).await.unwrap();
    });
    let client = reqwest::Client::new();
    let response = client
        .post(format!("{base}/api/v1/chat/direct"))
        .bearer_auth("user-1")
        .json(&json!({"email":"b@example.test"}))
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::OK);
    let conversation = response.json::<Value>().await.unwrap()["data"]["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let messages = format!("{base}/api/v1/chat/conversations/{conversation}/messages");
    let payload = json!({"clientMessageId":Uuid::new_v4(),"text":"hello"});
    let (a, b) = tokio::join!(
        client
            .post(&messages)
            .bearer_auth("user-1")
            .json(&payload)
            .send(),
        client
            .post(&messages)
            .bearer_auth("user-1")
            .json(&payload)
            .send()
    );
    for r in [a.unwrap(), b.unwrap()] {
        assert_eq!(r.status(), StatusCode::OK);
        assert_eq!(r.json::<Value>().await.unwrap()["data"]["seq"], "1");
    }
    let mut conflict = payload.clone();
    conflict["text"] = json!("different");
    assert_eq!(
        client
            .post(&messages)
            .bearer_auth("user-1")
            .json(&conflict)
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::CONFLICT
    );
    assert_eq!(
        client
            .get(&messages)
            .bearer_auth("user-3")
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::FORBIDDEN
    );
    assert_eq!(
        client.get(&messages).send().await.unwrap().status(),
        StatusCode::UNAUTHORIZED
    );
    let mut forged = payload.clone();
    forged["body"] = json!({"type":"card"});
    let rejected = client
        .post(&messages)
        .bearer_auth("user-1")
        .json(&forged)
        .send()
        .await
        .unwrap();
    assert!(rejected.status().is_client_error());
    assert_eq!(
        rejected.json::<Value>().await.unwrap()["code"],
        "VALIDATION_ERROR"
    );

    let event = json!({"eventId":Uuid::new_v4(), "type":"WORKSPACE_INVITATION_CREATED", "invitationId":Uuid::new_v4(),
        "senderId":"1","recipientId":"2","workspaceId":"42","workspaceName":"Test", "expiresAt":"2027-01-01T00:00:00Z"});
    for _ in 0..2 {
        assert_eq!(
            client
                .post(format!("{base}/internal/v1/events"))
                .header("X-Internal-Chat-Token", TOKEN)
                .json(&event)
                .send()
                .await
                .unwrap()
                .status(),
            StatusCode::OK
        );
    }
    let mut changed = event.clone();
    changed["workspaceName"] = json!("Changed");
    assert_eq!(
        client
            .post(format!("{base}/internal/v1/events"))
            .header("X-Internal-Chat-Token", TOKEN)
            .json(&changed)
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::CONFLICT
    );
    assert_eq!(
        client
            .post(format!("{base}/internal/v1/events"))
            .json(&event)
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::FORBIDDEN
    );
    let history = client
        .get(format!("{messages}?afterSeq=0"))
        .bearer_auth("user-2")
        .send()
        .await
        .unwrap()
        .json::<Value>()
        .await
        .unwrap();
    assert_eq!(history["data"].as_array().unwrap().len(), 2);
    assert_eq!(history["data"][1]["body"]["type"], "card");
    assert_eq!(history["data"][1]["seq"], "2");
    // Invalid conflicting retry rolls back without consuming a sequence.
    let newest = client
        .post(&messages)
        .bearer_auth("user-2")
        .json(&json!({"clientMessageId":Uuid::new_v4(),"text":"reply"}))
        .send()
        .await
        .unwrap()
        .json::<Value>()
        .await
        .unwrap();
    assert_eq!(newest["data"]["seq"], "3");
    let group = client
        .post(format!("{base}/api/v1/chat/workspaces/42"))
        .bearer_auth("user-1")
        .send()
        .await
        .unwrap()
        .json::<Value>()
        .await
        .unwrap();
    let group_id = group["data"]["id"].as_str().unwrap();
    allowed.store(false, Ordering::SeqCst);
    assert_eq!(
        client
            .get(format!(
                "{base}/api/v1/chat/conversations/{group_id}/messages"
            ))
            .bearer_auth("user-1")
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::FORBIDDEN
    );
    core_task.abort();
    assert_eq!(
        client
            .get(&messages)
            .bearer_auth("user-1")
            .send()
            .await
            .unwrap()
            .status(),
        StatusCode::SERVICE_UNAVAILABLE
    );
    chat_task.abort();
    pool.close().await;
    // Only this invocation's random schema in the explicitly named test database is removed.
    sqlx::query(&format!("DROP SCHEMA {schema} CASCADE"))
        .execute(&admin)
        .await
        .unwrap();
    admin.close().await;
}
