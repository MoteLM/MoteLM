//! PC-side control plane for Bicycle.
//!
//! Layering (see `ARCHITECTURE.md`):
//!
//! - [`control`]: pairing & API keys (`control::access`), model catalog/downloads
//!   (`control::models`), discovery, registry, worker links and scheduling (`control::nodes`).
//! - [`inference`]: model placement, generation streaming, embeddings and routing policy.
//! - [`conversations`]: durable `/v1` conversation history and session locks.
//! - [`api`]: HTTP transport adapters (`/v1`, `/control`, model file server).
//!
//! The PC knowledge base and local Worker run as separate services/crates and
//! reach the Router through HTTP `/v1` and the worker gRPC protocol.
//!
//! Unit tests live next to the code they test in `#[cfg(test)]` modules; `tests/`
//! only holds end-to-end and cross-module integration tests.

pub mod api;
pub mod cli;
pub mod config;
pub mod control;
pub mod conversations;
pub(crate) mod db;
pub mod inference;
pub mod logging;
pub(crate) mod logos;
pub(crate) mod private_file;
pub mod server;
pub mod shutdown;
pub mod state;
pub(crate) mod trace;
