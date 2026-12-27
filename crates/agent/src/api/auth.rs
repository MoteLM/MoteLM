//! Bearer-token authentication for the Agent `/control/*` API.

use axum::http::{HeaderMap, header};

use crate::{api::errors::ApiError, state::AgentState};

/// Require the independent Agent token (never the Router pairing token or
/// Router `/v1` API key).
pub fn authorize(state: &AgentState, headers: &HeaderMap) -> Result<(), ApiError> {
    let provided = headers
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "));
    let Some(token) = provided else {
        return Err(ApiError::Unauthorized);
    };
    if state.token.matches(token) {
        Ok(())
    } else {
        Err(ApiError::Unauthorized)
    }
}
