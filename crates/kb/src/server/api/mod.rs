//! HTTP transport adapters for the knowledge base service.

pub mod kb;

pub use super::errors::KbApiError;

use axum::{
    Json, Router,
    body::Body,
    extract::{DefaultBodyLimit, Request},
    http::{HeaderMap, HeaderName, HeaderValue, Method, StatusCode, header},
    response::Response,
    routing::{delete, get, post},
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

use super::{config::KbConfig, state::KbState};

const X_REQUEST_ID: HeaderName = HeaderName::from_static("x-request-id");

pub fn build_router(state: KbState) -> Router {
    let cors = cors_layer(&state.config);
    let body_limit = state.config.max_body_mb.saturating_mul(1024 * 1024);

    let middleware = ServiceBuilder::new()
        .layer(SetRequestIdLayer::x_request_id(MakeRequestUuid))
        .layer(PropagateRequestIdLayer::x_request_id())
        .layer(SetSensitiveRequestHeadersLayer::new([
            header::AUTHORIZATION,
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
                    "kb.http.request",
                    method = %request.method(),
                    path = request.uri().path(),
                    request_id,
                )
            }),
        )
        .layer(axum::middleware::from_fn(request_trace_id))
        .layer(cors)
        .layer(DefaultBodyLimit::max(body_limit))
        .layer(CatchPanicLayer::custom(panic_response));

    Router::new()
        .route("/healthz", get(healthz))
        .route(
            "/control/kb/collections",
            get(kb::list_collections).post(kb::create_collection),
        )
        .route(
            "/control/kb/collections/{id}",
            delete(kb::delete_collection),
        )
        .route(
            "/control/kb/collections/{id}/documents",
            get(kb::list_documents).post(kb::add_document),
        )
        .route("/control/kb/collections/{id}/search", post(kb::search))
        .route("/control/kb/query", post(kb::console_query))
        .route("/control/kb/documents/{id}/chunks", get(kb::list_chunks))
        .route("/control/kb/documents/{id}", delete(kb::delete_document))
        .route("/v1/kb/query", post(kb::v1_query))
        .layer(middleware)
        .with_state(state)
}

pub(crate) fn authorize(state: &KbState, headers: &HeaderMap) -> Result<(), KbApiError> {
    let provided = headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "));
    let Some(token) = provided else {
        return Err(KbApiError::Unauthorized);
    };
    if state.token.matches(token) {
        Ok(())
    } else {
        Err(KbApiError::Unauthorized)
    }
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
        service: "bicycle-kb-service",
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
    super::trace::scope(request_id, next.run(request)).await
}

fn panic_response(err: Box<dyn std::any::Any + Send + 'static>) -> Response {
    let message = err
        .downcast_ref::<&str>()
        .copied()
        .or_else(|| err.downcast_ref::<String>().map(String::as_str))
        .unwrap_or("unknown panic");
    tracing::error!(%message, "KB HTTP handler panicked");
    super::errors::control_error(StatusCode::INTERNAL_SERVER_ERROR, "internal server error")
}

fn cors_layer(config: &KbConfig) -> CorsLayer {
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
        .allow_methods([Method::GET, Method::POST, Method::DELETE])
        .allow_headers([header::AUTHORIZATION, header::CONTENT_TYPE, X_REQUEST_ID])
        .expose_headers(expose)
}
