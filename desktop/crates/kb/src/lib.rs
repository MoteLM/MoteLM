//! Knowledge base core for Bicycle: document chunking, SQLite chunk/vector
//! storage with hybrid vector + BM25 retrieval, and RAG query orchestration
//! with citations.
//!
//! The core crate never talks to a worker or an HTTP server directly. Model
//! operations (model catalog lookup, `"auto"` routing, embeddings and chat
//! generation) go through the [`KbHost`](service::KbHost) trait. The optional
//! `service` feature adds the PC knowledge-base HTTP service and a `KbHost`
//! implementation that calls the local Router `/v1` HTTP API.

pub mod chunk;
mod db;
pub(crate) mod score;
pub mod service;
#[cfg(feature = "service")]
pub mod server;
pub mod store;

pub use chunk::{DEFAULT_CHUNK_CHARS, DEFAULT_CHUNK_OVERLAP, chunk_text};
pub(crate) use score::normalize;
pub use store::{
    DB_FILE, DEFAULT_TOP_K, KbChunk, KbChunkHit, KbCollection, KbDocument, KbError, KbStore,
    MAX_TOP_K,
};
