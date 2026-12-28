//! `GET/POST /control/agents` and `GET/PATCH/DELETE /control/agents/{id}`.
//!
//! Transport adapter over [`bicycle_llm::agent::store::AgentStore`]:
//! request/response shapes only, with validation and persistence in the
//! profile store.

use axum::{
    Json,
    extract::{Path, State},
    http::{HeaderMap, StatusCode},
};
use bicycle_llm::agent::profile::{AgentInput, AgentProfile};
use serde_json::{Value, json};

use crate::{
    api::{ApiError, auth::authorize},
    state::AgentState,
};

/// `GET /control/agents`
pub async fn list_agents(
    State(state): State<AgentState>,
    headers: HeaderMap,
) -> Result<Json<Vec<AgentProfile>>, ApiError> {
    authorize(&state, &headers)?;
    Ok(Json(state.agents().list().await?))
}

/// `GET /control/agents/{id}`
pub async fn get_agent(
    State(state): State<AgentState>,
    Path(id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<AgentProfile>, ApiError> {
    authorize(&state, &headers)?;
    state
        .agents()
        .get(&id)
        .await?
        .map(Json)
        .ok_or_else(|| ApiError::not_found(format!("agent {id:?} not found")))
}

/// `POST /control/agents`
pub async fn create_agent(
    State(state): State<AgentState>,
    headers: HeaderMap,
    Json(input): Json<AgentInput>,
) -> Result<(StatusCode, Json<AgentProfile>), ApiError> {
    authorize(&state, &headers)?;
    let profile = state.agents().create(input).await?;
    Ok((StatusCode::CREATED, Json(profile)))
}

/// `PATCH /control/agents/{id}`
pub async fn update_agent(
    State(state): State<AgentState>,
    Path(id): Path<String>,
    headers: HeaderMap,
    Json(input): Json<AgentInput>,
) -> Result<Json<AgentProfile>, ApiError> {
    authorize(&state, &headers)?;
    Ok(Json(state.agents().update(&id, input).await?))
}

/// `DELETE /control/agents/{id}`
pub async fn delete_agent(
    State(state): State<AgentState>,
    Path(id): Path<String>,
    headers: HeaderMap,
) -> Result<Json<Value>, ApiError> {
    authorize(&state, &headers)?;
    if !state.agents().delete(&id).await? {
        return Err(ApiError::not_found(format!("agent {id:?} not found")));
    }
    Ok(Json(json!({ "deleted": id })))
}
