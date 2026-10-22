use axum::{
    Json,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use serde_json::{Value, json};

pub struct AppError(pub StatusCode, pub &'static str, pub &'static str);
pub type Result<T> = std::result::Result<T, AppError>;

impl AppError {
    pub fn invalid() -> Self {
        Self(
            StatusCode::BAD_REQUEST,
            "VALIDATION_ERROR",
            "Invalid chat request",
        )
    }
    pub fn denied() -> Self {
        Self(StatusCode::FORBIDDEN, "FORBIDDEN", "Chat access denied")
    }
    pub fn unavailable() -> Self {
        Self(
            StatusCode::SERVICE_UNAVAILABLE,
            "SERVICE_UNAVAILABLE",
            "Chat dependency unavailable; retry later",
        )
    }
    pub fn conflict() -> Self {
        Self(
            StatusCode::CONFLICT,
            "MESSAGE_CONFLICT",
            "Retry ID was already used with different content",
        )
    }
}
impl IntoResponse for AppError {
    fn into_response(self) -> Response {
        (
            self.0,
            Json(json!({"code": self.1, "message": self.2, "data": null})),
        )
            .into_response()
    }
}
impl From<sqlx::Error> for AppError {
    fn from(error: sqlx::Error) -> Self {
        // Do not log SQL arguments, connection strings, tokens or message content.
        tracing::warn!(kind = ?std::mem::discriminant(&error), "chat database operation failed");
        Self::unavailable()
    }
}
pub fn ok(data: impl serde::Serialize) -> Json<Value> {
    Json(json!({"code": "OK", "message": "success", "data": data}))
}
