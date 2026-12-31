//! HTTP transport adapters for the Agent service (`/control/*` and `/healthz`).

pub mod agents;
pub mod auth;
pub mod errors;
pub mod sessions;
pub mod workspace;

pub use errors::ApiError;

use axum::{
    Json, Router,
    body::Body,
    extract::{DefaultBodyLimit, Request},
    http::{HeaderName, HeaderValue, Method, StatusCode, header},
    response::Response,
    routing::{get, post},
};
use serde::Serialize;
use tower::ServiceBuilder;
use tower_http::{
    catch_panic::CatchPanicLayer,
    cors::CorsLayer,
    request_id::{MakeRequestUuid, PropagateRequestIdLayer, RequestId, SetRequestIdLayer},
    sensitive_headers::SetSensitiveRequestHeadersLayer,
    trace::TraceLayer,
};

use crate::{config::AgentConfig, state::AgentState};

const X_REQUEST_ID: HeaderName = HeaderName::from_static("x-request-id");

/// Build the Agent HTTP router. Console routes are mounted under both
/// `/control/*` and the versioned `/control/v1/*` alias.
pub fn build_router(state: AgentState) -> Router {
    let cors = cors_layer(&state.config);
    let body_limit = state.config.max_body_mb.saturating_mul(1024 * 1024);

    let middleware = ServiceBuilder::new()
        .layer(SetRequestIdLayer::x_request_id(MakeRequestUuid))
        .layer(PropagateRequestIdLayer::x_request_id())
        .layer(SetSensitiveRequestHeadersLayer::new([
            header::AUTHORIZATION,
            HeaderName::from_static("api-key"),
            HeaderName::from_static("x-api-key"),
        ]))
        .layer(
            TraceLayer::new_for_http().make_span_with(|request: &Request<Body>| {
                let request_id = request
                    .extensions()
                    .get::<RequestId>()
                    .and_then(|id| id.header_value().to_str().ok())
                    .unwrap_or("-");
                tracing::info_span!(
                    "agent.http.request",
                    method = %request.method(),
                    path = request.uri().path(),
                    request_id,
                )
            }),
        )
        // Bind the request id into a task-local so the Agent's Router `/v1`
        // calls reuse the same x-request-id for end-to-end trace correlation.
        .layer(axum::middleware::from_fn(request_trace_id))
        .layer(cors)
        .layer(DefaultBodyLimit::max(body_limit))
        .layer(CatchPanicLayer::custom(panic_response));

    let control = Router::new()
        .route(
            "/sessions",
            get(sessions::list_sessions).post(sessions::create_session),
        )
        .route(
            "/sessions/{id}",
            get(sessions::session_detail)
                .patch(sessions::update_session)
                .delete(sessions::delete_session),
        )
        .route("/sessions/{id}/messages", post(sessions::send_message))
        .route("/sessions/{id}/stop", post(sessions::stop_message))
        .route(
            "/agents",
            get(agents::list_agents).post(agents::create_agent),
        )
        .route(
            "/agents/{id}",
            get(agents::get_agent)
                .patch(agents::update_agent)
                .delete(agents::delete_agent),
        )
        .route("/workspace", get(workspace::list))
        .route("/workspace/file", get(workspace::file))
        .route(
            "/workspace/dirs",
            get(workspace::dirs).post(workspace::create_dir),
        )
        .route("/workspace/roots", post(workspace::add_root))
        .route("/workspace/browse", get(workspace::browse));

    Router::new()
        .route("/healthz", get(healthz))
        .nest("/control", control.clone())
        .nest("/control/v1", control)
        .layer(middleware)
        .with_state(state)
}

#[derive(Debug, Clone, Serialize)]
struct HealthzResponse {
    status: &'static str,
    service: &'static str,
    version: &'static str,
}

async fn healthz() -> Json<HealthzResponse> {
    Json(HealthzResponse {
        status: "ok",
        service: "bicycle-agent",
        version: env!("CARGO_PKG_VERSION"),
    })
}

async fn request_trace_id(request: Request<Body>, next: axum::middleware::Next) -> Response {
    let request_id = request
        .extensions()
        .get::<RequestId>()
        .and_then(|id| id.header_value().to_str().ok())
        .or_else(|| {
            request
                .headers()
                .get(X_REQUEST_ID)
                .and_then(|value| value.to_str().ok())
        })
        .unwrap_or_default()
        .to_owned();
    crate::trace::scope(request_id, next.run(request)).await
}

fn panic_response(err: Box<dyn std::any::Any + Send + 'static>) -> Response {
    let message = err
        .downcast_ref::<&str>()
        .copied()
        .or_else(|| err.downcast_ref::<String>().map(String::as_str))
        .unwrap_or("unknown panic");
    tracing::error!(%message, "Agent HTTP handler panicked");
    errors::control_error(StatusCode::INTERNAL_SERVER_ERROR, "internal server error")
}

fn cors_layer(config: &AgentConfig) -> CorsLayer {
    let expose = [X_REQUEST_ID];
    if config.allowed_origins.is_empty() {
        return CorsLayer::permissive().expose_headers(expose);
    }
    let origins: Vec<HeaderValue> = config
        .allowed_origins
        .iter()
        .filter_map(|origin| origin.parse().ok())
        .collect();
    CorsLayer::new()
        .allow_origin(origins)
        .allow_methods([Method::GET, Method::POST, Method::PATCH, Method::DELETE])
        .allow_headers([header::AUTHORIZATION, header::CONTENT_TYPE, X_REQUEST_ID])
        .expose_headers(expose)
}
