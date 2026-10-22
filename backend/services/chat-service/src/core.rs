use crate::{
    AppState,
    error::{AppError, Result},
    model::positive_id,
};
use axum::http::{HeaderMap, StatusCode};
use serde::Deserialize;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Context {
    pub user_id: String,
    pub peer_id: Option<String>,
}
#[derive(Deserialize)]
struct Envelope {
    code: String,
    data: Option<Context>,
}

pub async fn context(
    state: &AppState,
    headers: &HeaderMap,
    workspace: Option<i64>,
    email: Option<&str>,
) -> Result<Context> {
    let bearer = headers
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .filter(|s| s.starts_with("Bearer ") && s.len() < 8192)
        .ok_or(AppError(
            StatusCode::UNAUTHORIZED,
            "UNAUTHORIZED",
            "Login required",
        ))?;
    let mut query = Vec::new();
    if let Some(id) = workspace {
        query.push(("workspaceId", id.to_string()));
    }
    if let Some(email) = email {
        query.push(("email", email.to_owned()));
    }
    let response = state
        .http
        .get(format!("{}/internal/v1/chat/context", state.core_url))
        .header("Authorization", bearer)
        .header("X-Internal-Chat-Token", &state.token)
        .query(&query)
        .send()
        .await
        .map_err(|_| AppError::unavailable())?;
    match response.status().as_u16() {
        401 => {
            return Err(AppError(
                StatusCode::UNAUTHORIZED,
                "UNAUTHORIZED",
                "Login required",
            ));
        }
        403 | 404 => return Err(AppError::denied()),
        200 => (),
        _ => return Err(AppError::unavailable()),
    }
    let envelope: Envelope = response.json().await.map_err(|_| AppError::unavailable())?;
    if envelope.code != "OK" {
        return Err(AppError::unavailable());
    }
    let data = envelope.data.ok_or_else(AppError::unavailable)?;
    positive_id(&data.user_id)?;
    Ok(data)
}
