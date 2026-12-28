//! Shared knowledge base service state injected into HTTP handlers.

use std::sync::Arc;

use bicycle_kb::{
    KbStore,
    service::{KbContext, KbServiceConfig},
};

use crate::{config::KbConfig, host::HttpKbHost, token::KbToken};

#[derive(Clone)]
pub struct KbState {
    pub config: Arc<KbConfig>,
    pub store: Arc<KbStore>,
    pub host: Arc<HttpKbHost>,
    pub token: KbToken,
}

impl KbState {
    pub fn context(&self) -> KbContext<HttpKbHost> {
        let config = &self.config;
        KbContext {
            config: KbServiceConfig {
                default_max_tokens: config.default_max_tokens.max(1),
                top_p: config.top_p,
                top_k: config.top_k,
                repeat_penalty: config.repeat_penalty,
                ttft_timeout: std::time::Duration::from_secs(config.timeout_secs.max(1)),
                token_timeout: std::time::Duration::from_secs(config.timeout_secs.max(1)),
                auto_model: "auto".to_owned(),
            },
            kb: self.store.clone(),
            host: self.host.clone(),
        }
    }
}
