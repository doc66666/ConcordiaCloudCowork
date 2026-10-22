mod core;
mod error;
mod model;
mod routes;
mod store;
#[cfg(test)]
mod tests;

use axum::{
    Router,
    extract::{DefaultBodyLimit, Request, State},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use sqlx::postgres::PgPoolOptions;
use std::{env, sync::Arc, time::Duration};
use tokio::sync::Semaphore;

#[derive(Clone)]
pub struct AppState {
    pool: sqlx::PgPool,
    http: reqwest::Client,
    core_url: String,
    token: String,
    permits: Arc<Semaphore>,
}

async fn bounded(State(s): State<AppState>, request: Request, next: Next) -> Response {
    let Ok(_permit) = s.permits.try_acquire() else {
        return error::AppError::unavailable().into_response();
    };
    let mut response = match tokio::time::timeout(Duration::from_secs(8), next.run(request)).await {
        Ok(response) => response,
        Err(_) => error::AppError::unavailable().into_response(),
    };
    if response.status().is_client_error()
        && !response
            .headers()
            .get("content-type")
            .is_some_and(|v| v.as_bytes().starts_with(b"application/json"))
    {
        response = error::AppError(
            response.status(),
            "VALIDATION_ERROR",
            "Invalid chat route, parameters or body",
        )
        .into_response();
    }
    response
        .headers_mut()
        .insert("cache-control", "no-store".parse().expect("static header"));
    response
}
async fn health(State(s): State<AppState>) -> error::Result<axum::Json<serde_json::Value>> {
    sqlx::query("SELECT 1").execute(&s.pool).await?;
    Ok(error::ok(serde_json::json!({"status":"UP"})))
}
fn required(name: &str) -> Result<String, Box<dyn std::error::Error>> {
    env::var(name)
        .ok()
        .filter(|s| !s.is_empty())
        .ok_or_else(|| format!("Missing {name}").into())
}
#[tokio::main(worker_threads = 2)]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "chat_service=info".into()),
        )
        .init();
    let token = required("CHAT_INTERNAL_TOKEN")?;
    if token.len() < 32 {
        return Err("CHAT_INTERNAL_TOKEN must be at least 32 characters".into());
    }
    let core_url = env::var("CORE_BASE_URL")
        .unwrap_or_else(|_| "http://127.0.0.1:8080".into())
        .trim_end_matches('/')
        .to_string();
    let http = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(1))
        .timeout(Duration::from_secs(3))
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
    let pool = PgPoolOptions::new()
        .max_connections(5)
        .min_connections(0)
        .acquire_timeout(Duration::from_secs(2))
        .after_connect(|connection, _| {
            Box::pin(async move {
                sqlx::query("SET statement_timeout = '3000ms'")
                    .execute(&mut *connection)
                    .await?;
                sqlx::query("SET lock_timeout = '2000ms'")
                    .execute(connection)
                    .await?;
                Ok(())
            })
        })
        .connect(&required("DATABASE_URL")?)
        .await?;
    sqlx::migrate!().run(&pool).await?;
    let state = AppState {
        pool,
        http,
        core_url,
        token,
        permits: Arc::new(Semaphore::new(64)),
    };
    let app = app(state);
    let address = env::var("CHAT_BIND").unwrap_or_else(|_| "127.0.0.1:8092".into());
    let listener = tokio::net::TcpListener::bind(&address).await?;
    tracing::info!(%address, "chat service listening (HTTP polling MVP)");
    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown())
        .await?;
    Ok(())
}

async fn shutdown() {
    #[cfg(unix)]
    {
        let mut terminate =
            tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
                .expect("install SIGTERM handler");
        tokio::select! { _ = tokio::signal::ctrl_c() => (), _ = terminate.recv() => () }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

fn app(state: AppState) -> Router {
    Router::new()
        .route("/health", get(health))
        .route("/api/v1/chat/conversations", get(routes::conversations))
        .route("/api/v1/chat/direct", post(routes::direct))
        .route("/api/v1/chat/workspaces/{id}", post(routes::workspace))
        .route(
            "/api/v1/chat/conversations/{id}/messages",
            get(routes::messages).post(routes::send),
        )
        .route("/internal/v1/events", post(routes::event))
        .layer(DefaultBodyLimit::max(32 * 1024))
        .layer(middleware::from_fn_with_state(state.clone(), bounded))
        .with_state(state)
}
