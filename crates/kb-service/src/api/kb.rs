//! Knowledge base console and `/v1/kb/query` handlers.

use axum::{
    Json,
    extract::{Path, State},
    http::HeaderMap,
};
use axum_extra::extract::Query;

use bicycle_kb::{
    KbChunk, KbCollection, KbDocument,
    service::{
        self, AddDocumentRequest, ChunkQuery, CreateCollectionRequest, KbQueryRequest,
        KbQueryResponse, SearchRequest, SearchResponse,
    },
};

use crate::{
    api::{KbApiError, authorize},
    state::KbState,
};

async fn refresh_catalog(state: &KbState) {
    if let Err(err) = state.host.refresh_catalog().await {
        tracing::debug!(%err, "could not refresh router model catalog");
    }
}

pub(crate) async fn list_collections(
    State(state): State<KbState>,
    headers: HeaderMap,
) -> Result<Json<Vec<KbCollection>>, KbApiError> {
    authorize(&state, &headers)?;
    Ok(Json(state.store.list_collections().await?))
}

pub(crate) async fn create_collection(
    State(state): State<KbState>,
    headers: HeaderMap,
    Json(req): Json<CreateCollectionRequest>,
) -> Result<Json<KbCollection>, KbApiError> {
    authorize(&state, &headers)?;
    refresh_catalog(&state).await;
    Ok(Json(
        service::create_collection(&state.context(), &req.name, &req.embedding_model).await?,
    ))
}

pub(crate) async fn delete_collection(
    State(state): State<KbState>,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> Result<Json<serde_json::Value>, KbApiError> {
    authorize(&state, &headers)?;
    if !state.store.delete_collection(&id).await? {
        return Err(KbApiError::not_found(format!(
            "collection {id:?} not found"
        )));
    }
    Ok(Json(serde_json::json!({ "deleted": id })))
}

pub(crate) async fn list_documents(
    State(state): State<KbState>,
    headers: HeaderMap,
    Path(collection_id): Path<String>,
) -> Result<Json<Vec<KbDocument>>, KbApiError> {
    authorize(&state, &headers)?;
    Ok(Json(state.store.list_documents(&collection_id).await?))
}

pub(crate) async fn add_document(
    State(state): State<KbState>,
    headers: HeaderMap,
    Path(collection_id): Path<String>,
    Json(req): Json<AddDocumentRequest>,
) -> Result<Json<KbDocument>, KbApiError> {
    authorize(&state, &headers)?;
    Ok(Json(
        service::add_document(&state.context(), &collection_id, &req.name, &req.content).await?,
    ))
}

pub(crate) async fn list_chunks(
    State(state): State<KbState>,
    headers: HeaderMap,
    Path(document_id): Path<String>,
    Query(query): Query<ChunkQuery>,
) -> Result<Json<Vec<KbChunk>>, KbApiError> {
    authorize(&state, &headers)?;
    Ok(Json(
        state
            .store
            .list_chunks(
                &document_id,
                query.limit.unwrap_or(200),
                query.offset.unwrap_or(0),
            )
            .await?,
    ))
}

pub(crate) async fn delete_document(
    State(state): State<KbState>,
    headers: HeaderMap,
    Path(id): Path<String>,
) -> Result<Json<serde_json::Value>, KbApiError> {
    authorize(&state, &headers)?;
    if !state.store.delete_document(&id).await? {
        return Err(KbApiError::not_found(format!("document {id:?} not found")));
    }
    Ok(Json(serde_json::json!({ "deleted": id })))
}

pub(crate) async fn search(
    State(state): State<KbState>,
    headers: HeaderMap,
    Path(collection_id): Path<String>,
    Json(req): Json<SearchRequest>,
) -> Result<Json<SearchResponse>, KbApiError> {
    authorize(&state, &headers)?;
    let hits = service::search(&state.context(), &collection_id, &req.query, req.top_k).await?;
    Ok(Json(SearchResponse { hits }))
}

pub(crate) async fn console_query(
    State(state): State<KbState>,
    headers: HeaderMap,
    Json(req): Json<KbQueryRequest>,
) -> Result<Json<KbQueryResponse>, KbApiError> {
    authorize(&state, &headers)?;
    Ok(Json(service::query(&state.context(), req).await?))
}

pub(crate) async fn v1_query(
    State(state): State<KbState>,
    headers: HeaderMap,
    Json(req): Json<KbQueryRequest>,
) -> Result<Json<KbQueryResponse>, KbApiError> {
    authorize(&state, &headers)?;
    Ok(Json(service::query(&state.context(), req).await?))
}
