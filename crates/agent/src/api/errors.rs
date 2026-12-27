//! HTTP error envelopes and domain error → wire mapping for the Agent API.

use axum::{
    Json,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use bicycle_llm::agent::store::AgentError as ProfileError;
use serde::Serialize;

use crate::{service::SendMessageError, store::SessionError, workspace::WorkspaceError};

/// Console wire envelope: `{"error": "..."}`.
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

fn bad_request(message: &str) -> Response {
    control_error(StatusCode::BAD_REQUEST, message)
}

fn unauthorized() -> Response {
    control_error(StatusCode::UNAUTHORIZED, "unauthorized")
}

/// Log the underlying error server-side and return a generic 500 body.
fn internal(err: impl std::fmt::Display) -> Response {
    tracing::error!(%err, "internal server error");
    control_error(StatusCode::INTERNAL_SERVER_ERROR, "internal server error")
}

/// Aggregated error for the Agent control plane (`/control/*`).
#[derive(Debug, thiserror::Error)]
pub enum ApiError {
    #[error("{0}")]
    BadRequest(String),
    #[error("{0}")]
    NotFound(String),
    #[error("{0}")]
    Conflict(String),
    #[error("unauthorized")]
    Unauthorized,
    #[error(transparent)]
    Workspace(#[from] WorkspaceError),
    #[error(transparent)]
    SendMessage(#[from] SendMessageError),
    #[error(transparent)]
    Store(#[from] SessionError),
    #[error(transparent)]
    Profile(#[from] ProfileError),
    #[error(transparent)]
    Io(#[from] std::io::Error),
}

impl ApiError {
    pub(crate) fn bad_request(message: impl Into<String>) -> Self {
        Self::BadRequest(message.into())
    }

    pub(crate) fn not_found(message: impl Into<String>) -> Self {
        Self::NotFound(message.into())
    }

    pub(crate) fn session_not_found(session_id: &str) -> Self {
        Self::NotFound(format!("session {session_id:?} not found"))
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        match self {
            Self::BadRequest(message) => bad_request(&message),
            Self::NotFound(message) => control_error(StatusCode::NOT_FOUND, message),
            Self::Conflict(message) => control_error(StatusCode::CONFLICT, message),
            Self::Unauthorized => unauthorized(),
            Self::Workspace(err) => match err {
                err @ (WorkspaceError::CreateRoot { .. } | WorkspaceError::OpenRoot { .. }) => {
                    internal(err)
                }
                other => bad_request(&other.to_string()),
            },
            Self::SendMessage(err) => match err {
                SendMessageError::SessionNotFound(_) => {
                    control_error(StatusCode::NOT_FOUND, err.to_string())
                }
                SendMessageError::SessionBusy => {
                    control_error(StatusCode::CONFLICT, err.to_string())
                }
                SendMessageError::Store(err) => internal(err),
                SendMessageError::EmptyContent
                | SendMessageError::ModelRequired
                | SendMessageError::Workspace(_) => {
                    control_error(StatusCode::BAD_REQUEST, err.to_string())
                }
            },
            Self::Store(err) => internal(err),
            Self::Profile(err) => match err {
                ProfileError::Sqlite(err) => internal(err),
                ProfileError::Invalid(message) => bad_request(&message),
                ProfileError::NotFound(id) => {
                    control_error(StatusCode::NOT_FOUND, format!("agent {id:?} not found"))
                }
                ProfileError::Protected => control_error(
                    StatusCode::CONFLICT,
                    "the default agent profile cannot be deleted",
                ),
            },
            Self::Io(err) => internal(err),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io;

    async fn body_text(response: Response) -> String {
        let bytes = axum::body::to_bytes(response.into_body(), usize::MAX)
            .await
            .unwrap();
        String::from_utf8(bytes.to_vec()).unwrap()
    }

    #[tokio::test]
    async fn workspace_error_separates_client_faults_from_internal_failures() {
        let bad = ApiError::Workspace(WorkspaceError::PathEscape {
            path: "../x".to_owned(),
        })
        .into_response();
        assert_eq!(bad.status(), StatusCode::BAD_REQUEST);

        let internal_failure = ApiError::Workspace(WorkspaceError::CreateRoot {
            source: io::Error::other("/private/internal/path"),
        })
        .into_response();
        assert_eq!(internal_failure.status(), StatusCode::INTERNAL_SERVER_ERROR);
        let text = body_text(internal_failure).await;
        assert!(text.contains("internal server error"), "{text}");
        assert!(!text.contains("/private/internal/path"), "{text}");
    }
}
