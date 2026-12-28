//! Per-session single-flight locks shared by the Router `/v1` endpoints.
//!
//! A phone has a single KV slot, so two generations of the same conversation
//! must never run at once. Locks live as long as the Router process.

use std::{collections::HashMap, sync::Arc};

/// One single-flight lock per session, shared across HTTP handlers.
#[derive(Clone, Default)]
pub struct SessionRuntimes {
    inner: Arc<tokio::sync::Mutex<HashMap<String, Arc<tokio::sync::Mutex<()>>>>>,
}

impl std::fmt::Debug for SessionRuntimes {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SessionRuntimes").finish_non_exhaustive()
    }
}

impl SessionRuntimes {
    /// Take the session's lock when it is free; `None` means a generation is
    /// already running for that session.
    pub async fn try_lock(&self, session_id: &str) -> Option<tokio::sync::OwnedMutexGuard<()>> {
        let lock = {
            let mut map = self.inner.lock().await;
            map.entry(session_id.to_owned()).or_default().clone()
        };
        lock.try_lock_owned().ok()
    }

    /// Wait up to `timeout` for the session's lock; `None` on timeout.
    pub async fn lock_timeout(
        &self,
        session_id: &str,
        timeout: std::time::Duration,
    ) -> Option<tokio::sync::OwnedMutexGuard<()>> {
        let lock = {
            let mut map = self.inner.lock().await;
            map.entry(session_id.to_owned()).or_default().clone()
        };
        tokio::time::timeout(timeout, lock.lock_owned()).await.ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn session_locks_are_single_flight() {
        let runtimes = SessionRuntimes::default();
        let first = runtimes.try_lock("s1").await.expect("first lock");
        assert!(
            runtimes.try_lock("s1").await.is_none(),
            "one generation per session"
        );
        assert!(
            runtimes.try_lock("s2").await.is_some(),
            "sessions are independent"
        );
        drop(first);
        assert!(
            runtimes.try_lock("s1").await.is_some(),
            "released after the guard drops"
        );
    }

    #[tokio::test]
    async fn session_lock_timeout_queues_then_expires() {
        let runtimes = SessionRuntimes::default();
        let first = runtimes.try_lock("q1").await.expect("first lock");
        assert!(
            runtimes
                .lock_timeout("q1", std::time::Duration::from_millis(20))
                .await
                .is_none(),
            "busy session times out while held"
        );

        let waiter_runtimes = runtimes.clone();
        let waiter = tokio::spawn(async move {
            waiter_runtimes
                .lock_timeout("q1", std::time::Duration::from_secs(5))
                .await
                .is_some()
        });
        tokio::time::sleep(std::time::Duration::from_millis(20)).await;
        assert!(
            !waiter.is_finished(),
            "waiter queues instead of failing fast"
        );
        drop(first);
        assert!(waiter.await.unwrap(), "waiter acquires after release");
    }
}
