//! Token estimation and the hard prompt budget.
//!
//! Core estimation and budget primitives live in [`bicycle_protocol::budget`]
//! and are re-exported here alongside [`estimate_messages_tokens`] for
//! [`crate::provider::Message`].

pub use bicycle_protocol::budget::*;

/// Rough token count of a message list, including per-message framing.
pub fn estimate_messages_tokens(messages: &[crate::provider::Message]) -> usize {
    messages
        .iter()
        .map(|message| estimate_tokens(&message.content).saturating_add(4))
        .sum()
}
