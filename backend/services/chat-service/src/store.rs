use crate::{
    error::{AppError, Result},
    model::{Conversation, Message},
};
use serde_json::Value;
use sqlx::{PgPool, Postgres, Transaction};
use uuid::Uuid;

pub const MESSAGE_COLUMNS: &str = "conversation_id, seq::text AS seq, sender_id::text AS sender_id, client_message_id, body, created_at";

pub async fn direct(tx: &mut Transaction<'_, Postgres>, a: i64, b: i64) -> Result<Conversation> {
    // A conflict locks the same conversation row; all writers therefore use the same sequence allocator.
    Ok(sqlx::query_as("INSERT INTO chat_conversation(id,kind,user_low,user_high) VALUES($1,'DIRECT',$2,$3) ON CONFLICT(user_low,user_high) DO UPDATE SET user_low=EXCLUDED.user_low RETURNING *")
        .bind(Uuid::new_v4()).bind(a.min(b)).bind(a.max(b)).fetch_one(&mut **tx).await?)
}
pub async fn get(pool: &PgPool, id: Uuid) -> Result<Conversation> {
    sqlx::query_as("SELECT * FROM chat_conversation WHERE id=$1")
        .bind(id)
        .fetch_optional(pool)
        .await?
        .ok_or_else(AppError::denied)
}
pub async fn append(
    tx: &mut Transaction<'_, Postgres>,
    conversation: Uuid,
    sender: i64,
    client_id: Uuid,
    body: Value,
) -> Result<Message> {
    // Lock BEFORE the dedupe check and increment. Sequence order follows commit order for this chat.
    sqlx::query("SELECT id FROM chat_conversation WHERE id=$1 FOR UPDATE")
        .bind(conversation)
        .fetch_one(&mut **tx)
        .await?;
    let previous: Option<Message> = sqlx::query_as(&format!("SELECT {MESSAGE_COLUMNS} FROM chat_message WHERE conversation_id=$1 AND sender_id=$2 AND client_message_id=$3"))
        .bind(conversation).bind(sender).bind(client_id).fetch_optional(&mut **tx).await?;
    if let Some(message) = previous {
        if message.body != body {
            return Err(AppError::conflict());
        }
        return Ok(message);
    }
    let seq: i64 = sqlx::query_scalar("UPDATE chat_conversation SET last_seq=last_seq+1, updated_at=CURRENT_TIMESTAMP WHERE id=$1 RETURNING last_seq")
        .bind(conversation).fetch_one(&mut **tx).await?;
    Ok(sqlx::query_as(&format!("INSERT INTO chat_message(conversation_id,seq,sender_id,client_message_id,body) VALUES($1,$2,$3,$4,$5) RETURNING {MESSAGE_COLUMNS}"))
        .bind(conversation).bind(seq).bind(sender).bind(client_id).bind(body).fetch_one(&mut **tx).await?)
}
