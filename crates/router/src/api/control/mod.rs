//! `/control/*` and versioned `/control/v1/*` control-plane endpoints.

#[cfg(feature = "builtin-agent")]
pub mod agents;
pub mod api_keys;
pub mod downloads;
pub mod kb;
pub mod logs;
pub mod overview;
pub mod pairing;
pub mod sessions;
pub mod workers;
pub mod workspace;

use axum::{
    Router,
    routing::{delete, get, patch, post, put},
};

use crate::state::AppState;

/// Stable headless control-plane routes mounted under both `/control/*` and
/// `/control/v1/*`. Every handler enforces [`crate::api::auth::authorize`].
fn core_routes() -> Router<AppState> {
    Router::new()
        .route("/overview", get(overview::overview))
        .route(
            "/devices/{device_id}",
            patch(workers::rename_device).delete(workers::remove_device),
        )
        .route("/workers/{device_id}/load", post(workers::load_worker))
        .route("/workers/{device_id}/unload", post(workers::unload_worker))
        .route("/workers/{device_id}/switch", post(workers::switch_worker))
        .route("/workers/{device_id}/sync", post(workers::sync_worker))
        .route(
            "/workers/{device_id}/sampling",
            put(workers::set_worker_sampling),
        )
        .route(
            "/workers/{device_id}/delete-model",
            post(workers::delete_worker_model),
        )
        .route("/pairing", get(pairing::pairing))
        .route("/pairing/rotate", post(pairing::rotate_pairing))
        .route("/pairing/requests", get(pairing::pairing_requests))
        .route(
            "/pairing/requests/{id}",
            post(pairing::decide_pairing_request),
        )
        .route(
            "/downloads",
            get(downloads::list_downloads).delete(downloads::clear_downloads),
        )
        .route("/downloads/events", get(downloads::download_events))
        .route("/downloads/{model_id}", post(downloads::start_download))
        .route(
            "/downloads/{model_id}/cancel",
            post(downloads::cancel_download),
        )
        .route("/models/{model_id}", delete(downloads::delete_model))
        .route(
            "/models/{model_id}/sources/probe",
            post(downloads::probe_model_sources),
        )
}

/// Additional desktop-console routes kept under `/control/*` only.
fn console_routes() -> Router<AppState> {
    let router = Router::new()
        .route("/logs", get(logs::logs))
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
        .route(
            "/api-keys",
            get(api_keys::list_keys).post(api_keys::create_key),
        )
        .route(
            "/api-keys/{id}",
            get(api_keys::get_key)
                .patch(api_keys::update_key)
                .delete(api_keys::delete_key),
        )
        .route("/api-keys/{id}/rotate", post(api_keys::rotate_key))
        .route(
            "/kb/collections",
            get(kb::list_collections).post(kb::create_collection),
        )
        .route("/kb/collections/{id}", delete(kb::delete_collection))
        .route(
            "/kb/collections/{id}/documents",
            get(kb::list_documents).post(kb::add_document),
        )
        .route("/kb/collections/{id}/search", post(kb::search))
        .route("/kb/query", post(kb::console_query))
        .route("/kb/documents/{id}/chunks", get(kb::list_chunks))
        .route("/kb/documents/{id}", delete(kb::delete_document))
        .route("/workspace", get(workspace::list))
        .route("/workspace/file", get(workspace::file))
        .route(
            "/workspace/dirs",
            get(workspace::dirs).post(workspace::create_dir),
        )
        .route("/workspace/roots", post(workspace::add_root))
        .route("/workspace/browse", get(workspace::browse));

    #[cfg(feature = "builtin-agent")]
    let router = router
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
        );

    router
}

pub fn routes(_state: &AppState) -> Router<AppState> {
    let control = core_routes()
        .merge(console_routes())
        .nest("/v1", core_routes());

    Router::new().nest("/control", control)
}
