//! Shared protocol types for Bicycle.
//!
//! This crate is the single source of truth for:
//!
//! - the wire contract between the PC router and phone workers
//!   (`proto/bicycle/v1/worker.proto`),
//! - the model manifest served by the PC repository
//!   (`schemas/model-manifest.schema.json`),
//! - state machines shared by both ends (sync, switching, runtime),
//! - shared tool envelope, GBNF grammar, token budget and sandboxed workspace
//!   utilities reused by the router, workers and agent core.

pub mod anthropic;
pub mod budget;
pub mod config;
pub mod error;
pub mod grammar;
pub mod index;
pub mod manifest;
pub mod openai;
pub mod pairing;
pub mod responses;
pub mod session;
pub mod state;
pub mod time;
pub mod tls;
pub mod tools;
pub mod v1;
pub mod version;
pub mod workspace;

pub use error::{ErrorCode, ProtocolError};
pub use version::{MANIFEST_SCHEMA_VERSION, PROTOCOL_VERSION};
