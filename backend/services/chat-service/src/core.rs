use crate::{
    AppState,
    error::{AppError, Result},
    model::positive_id,
};
use axum::http::{HeaderMap, StatusCode};
use serde::Deserialize;
use serde_json::Value;
use std::collections::HashMap;

// Call only AFTER authorizing the conversation / selecting the caller's own conversation list.
pub async fn profiles(
    state: &AppState,
    headers: &HeaderMap,
    mut ids: Vec<i64>,
) -> Result<HashMap<String, Value>> {
    ids.retain(|id| *id > 0);
    ids.sort_unstable();
    ids.dedup();
    if ids.is_empty() {
        return Ok(HashMap::new());
    }
    if ids.len() > 100 {
        return Err(AppError::invalid());
    }
    let bearer = headers
        .get("authorization")
        .and_then(|v| v.to_str().ok())
        .ok_or_else(AppError::denied)?;
    let response = state
        .http
        .get(format!("{}/internal/v1/chat/profiles", state.core_url))
        .header("Authorization", bearer)
        .header("X-Internal-Chat-Token", &state.token)
        .query(&[(
            "ids",
            ids.iter().map(i64::to_string).collect::<Vec<_>>().join(","),
        )])
        .send()
        .await
        .map_err(|_| AppError::unavailable())?;
    if !response.status().is_success() {
        return Err(AppError::unavailable());
    }
    let body: Value = response.json().await.map_err(|_| AppError::unavailable())?;
    if body["code"] != "OK" {
        return Err(AppError::unavailable());
    }
    let rows = body["data"].as_array().ok_or_else(AppError::unavailable)?;
    Ok(rows
        .iter()
        .filter_map(|v| v["id"].as_str().map(|id| (id.to_owned(), v.clone())))
        .collect())
}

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
