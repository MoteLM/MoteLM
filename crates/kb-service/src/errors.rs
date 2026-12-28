//! HTTP error envelopes for the knowledge base service.

use axum::{
    Json,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use bicycle_kb::{
    KbError,
    service::{KbServiceError, KbUpstreamError},
};
use serde::Serialize;

#[derive(Debug, Clone)]
pub struct OpenAiError {
    pub status: StatusCode,
    pub kind: String,
    pub message: String,
    pub param: Option<String>,
    pub code: Option<String>,
}

impl OpenAiError {
    pub fn new(
        status: StatusCode,
        kind: impl Into<String>,
        message: impl Into<String>,
        param: Option<&str>,
        code: Option<&str>,
    ) -> Self {
        Self {
            status,
            kind: kind.into(),
            message: message.into(),
            param: param.map(str::to_owned),
            code: code.map(str::to_owned),
        }
    }
}

#[derive(Debug, Clone, Serialize)]
struct ErrorBody {
    message: String,
    #[serde(rename = "type")]
    kind: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    param: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    code: Option<String>,
}

#[derive(Debug, Serialize)]
struct ErrorEnvelope {
    error: ErrorBody,
}

impl IntoResponse for OpenAiError {
    fn into_response(self) -> Response {
        (
            self.status,
            Json(ErrorEnvelope {
                error: ErrorBody {
                    message: self.message,
                    kind: self.kind,
                    param: self.param,
                    code: self.code,
                },
            }),
        )
            .into_response()
    }
}

pub(crate) fn openai_error(
    status: StatusCode,
    kind: &str,
    message: impl Into<String>,
    param: Option<&str>,
    code: Option<&str>,
) -> Response {
    OpenAiError::new(status, kind, message, param, code).into_response()
}

#[derive(Debug, Clone, Serialize)]
pub struct ControlError {
    pub error: String,
}

pub(crate) fn control_error(status: StatusCode, message: impl Into<String>) -> Response {
    (
        status,
        Json(ControlError {
            error: message.into(),
        }),
    )
        .into_response()
}

fn internal(err: impl std::fmt::Display) -> Response {
    tracing::error!(%err, "internal server error");
    control_error(StatusCode::INTERNAL_SERVER_ERROR, "internal server error")
}

fn upstream_into_response(err: KbUpstreamError) -> Response {
    let status = StatusCode::from_u16(err.status).unwrap_or(StatusCode::BAD_GATEWAY);
    openai_error(
        status,
        &err.kind,
        err.message,
        err.param.as_deref(),
        err.code.as_deref(),
    )
}

pub fn kb_error_into_response(err: KbError) -> Response {
    match err {
        KbError::CollectionNotFound(id) => control_error(
            StatusCode::NOT_FOUND,
            format!("collection {id:?} not found"),
        ),
        KbError::DocumentNotFound(id) => {
            control_error(StatusCode::NOT_FOUND, format!("document {id:?} not found"))
        }
        KbError::DimensionMismatch { expected, got } => control_error(
            StatusCode::BAD_REQUEST,
            format!("embedding dimension mismatch: expected {expected}, got {got}"),
        ),
        KbError::Db(err) => internal(err),
        KbError::Migrate(err) => internal(err),
        KbError::Io(err) => internal(err),
    }
}

pub fn kb_service_error_into_response(err: KbServiceError) -> Response {
    match err {
        KbServiceError::InvalidInput {
            message,
            param,
            code,
        } => match (param, code) {
            (None, None) => control_error(StatusCode::BAD_REQUEST, message),
            (param, code) => openai_error(
                StatusCode::BAD_REQUEST,
                "invalid_request_error",
                message,
                param,
                code,
            ),
        },
        KbServiceError::ModelNotFound { model, openai } => {
            let message = format!("The model `{model}` does not exist.");
            if openai {
                openai_error(
                    StatusCode::NOT_FOUND,
                    "invalid_request_error",
                    message,
                    Some("model"),
                    Some("model_not_found"),
                )
            } else {
                control_error(StatusCode::NOT_FOUND, message)
            }
        }
        KbServiceError::CollectionNotFound { message, openai } => {
            if openai {
                openai_error(
                    StatusCode::NOT_FOUND,
                    "invalid_request_error",
                    message,
                    Some("collection_id"),
                    Some("collection_not_found"),
                )
            } else {
                control_error(StatusCode::NOT_FOUND, message)
            }
        }
        KbServiceError::Kb(err) => kb_error_into_response(err),
        KbServiceError::Upstream(err) => upstream_into_response(err),
        KbServiceError::SessionBusy => openai_error(
            StatusCode::CONFLICT,
            "invalid_request_error",
            "Another knowledge base query is already running for this collection.",
            None,
            Some("session_busy"),
        ),
        KbServiceError::WorkerFailed { code, message } => openai_error(
            StatusCode::BAD_GATEWAY,
            "server_error",
            format!("worker error ({code}): {message}"),
            None,
            Some("worker_error"),
        ),
        KbServiceError::Timeout => openai_error(
            StatusCode::GATEWAY_TIMEOUT,
            "server_error",
            "The worker did not answer in time.",
            None,
            Some("worker_timeout"),
        ),
        KbServiceError::Disconnected => openai_error(
            StatusCode::BAD_GATEWAY,
            "server_error",
            "The worker connection closed.",
            None,
            Some("worker_disconnected"),
        ),
    }
}

/// Aggregated error for KB handlers.
#[derive(Debug, thiserror::Error)]
pub enum KbApiError {
    #[error("{0}")]
    BadRequest(String),
    #[error("{0}")]
    NotFound(String),
    #[error("unauthorized")]
    Unauthorized,
    #[error(transparent)]
    Kb(#[from] KbError),
    #[error(transparent)]
    Service(#[from] KbServiceError),
}

impl KbApiError {
    pub(crate) fn not_found(message: impl Into<String>) -> Self {
        Self::NotFound(message.into())
    }
}

impl IntoResponse for KbApiError {
    fn into_response(self) -> Response {
        match self {
            Self::BadRequest(message) => control_error(StatusCode::BAD_REQUEST, message),
            Self::NotFound(message) => control_error(StatusCode::NOT_FOUND, message),
            Self::Unauthorized => control_error(StatusCode::UNAUTHORIZED, "unauthorized"),
            Self::Kb(err) => kb_error_into_response(err),
            Self::Service(err) => kb_service_error_into_response(err),
        }
    }
}
