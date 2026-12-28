//! PC-side knowledge base service for Bicycle.
//!
//! Owns `kb.db` and the `/control/kb/*` + `/v1/kb/query` APIs, and reaches
//! models exclusively through the local Router `/v1` HTTP API.

pub mod api;
pub mod config;
pub mod errors;
pub mod host;
pub mod server;
pub mod state;
pub mod token;
pub(crate) mod trace;
