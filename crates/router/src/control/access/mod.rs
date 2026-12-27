//! Pairing and API-key authentication domain.

pub mod api_keys;
pub mod pairing;

use std::{fmt, sync::Arc};

/// Launch-level session control token supplied via CLI, stdin, or environment.
///
/// Kept opaque so it cannot be accidentally logged, formatted, or serialized.
/// When configured, `/control/*` accepts only this token and ignores the
/// persistent token in `pairing.json`.
#[derive(Clone)]
pub struct ControlToken(Arc<str>);

impl ControlToken {
    /// Wrap a raw token string, rejecting empty or whitespace-only values.
    pub fn new(raw: impl Into<String>) -> Option<Self> {
        let raw = raw.into();
        if raw.trim().is_empty() {
            return None;
        }
        Some(Self(Arc::from(raw)))
    }

    /// Compare a candidate bearer token against this launch-level token using
    /// constant-time comparison.
    pub fn matches(&self, candidate: &str) -> bool {
        pairing::constant_time_eq(candidate, &self.0)
    }
}

impl fmt::Debug for ControlToken {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("ControlToken(<redacted>)")
    }
}

#[cfg(test)]
mod tests {
    use super::ControlToken;

    #[test]
    fn rejects_empty_and_whitespace_only_tokens() {
        assert!(ControlToken::new("").is_none());
        assert!(ControlToken::new("   \t\r\n  ").is_none());
    }

    #[test]
    fn matches_exact_token_only() {
        let token = ControlToken::new("launch-secret-123").expect("valid token");
        assert!(token.matches("launch-secret-123"));
        assert!(!token.matches("launch-secret-124"));
        assert!(!token.matches("launch-secret-12"));
        assert!(!token.matches("launch-secret-1234"));
        assert!(!token.matches(""));
    }

    #[test]
    fn debug_redacts_secret_value() {
        let secret = "super-sensitive-token-value";
        let token = ControlToken::new(secret).expect("valid token");
        let rendered = format!("{token:?}");
        assert_eq!(rendered, "ControlToken(<redacted>)");
        assert!(!rendered.contains(secret));
    }
}
