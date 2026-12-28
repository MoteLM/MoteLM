//! Per-request correlation id propagated from the HTTP layer down to workers.
//!
//! The HTTP middleware stores the request's `x-request-id` in a tokio
//! task-local; domain dispatch reads it when it builds a worker `RouterMessage`
//! so the same id appears in Router logs, gRPC frames, Android worker logs and
//! the `:llm` process logs. Spawned background tasks that later dispatch model
//! calls must wrap their future with [`scope`] using [`current`] captured at
//! spawn time.

use std::future::Future;

tokio::task_local! {
    static REQUEST_ID: String;
}

/// The correlation id of the HTTP request currently being handled, or an empty
/// string outside an HTTP request (scheduled sync, startup, ...).
pub fn current() -> String {
    REQUEST_ID.try_with(Clone::clone).unwrap_or_default()
}

/// Run `future` with `request_id` bound as the current correlation id.
pub async fn scope<F: Future>(request_id: String, future: F) -> F::Output {
    REQUEST_ID.scope(request_id, future).await
}
