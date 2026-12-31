//! Optional PC knowledge-base HTTP service (`service` feature).
//!
//! Owns `kb.db`, the `/control/kb/*` + `/v1/kb/query` endpoints and the HTTP
//! [`KbHost`](crate::service::KbHost) implementation that talks to the local
//! Router exclusively through `/v1` requests.

pub mod api;
pub mod config;
pub mod errors;
pub mod host;
mod run;
pub mod state;
pub mod token;
pub(crate) mod trace;

pub use run::{BoundAddrs, ReadyEvent, RunOptions, run, run_with_options};
