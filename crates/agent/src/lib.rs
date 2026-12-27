//! PC-side Agent service for Bicycle.
//!
//! `bicycle-agent` owns desktop chat sessions, agent profiles, workspace
//! sandboxing and the `bicycle-llm` Agent loop. It is independent from
//! `bicycle-router`: model calls go over HTTP to the Router `/v1` API, carrying
//! `x-request-id` for trace correlation and `x-bicycle-affinity` for scheduler
//! affinity without Router session persistence.

pub mod api;
pub mod config;
pub(crate) mod db;
pub mod provider;
pub mod server;
pub mod service;
pub mod state;
pub mod store;
pub mod token;
pub(crate) mod trace;
pub mod workspace;
