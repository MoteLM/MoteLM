-- Router-owned `sessions.db`: `/v1` conversations/messages and stored
-- Responses API objects only. Agent sessions/profiles/workspace/tool data
-- live in `agent.db` (crates/agent/migrations/agent).

CREATE TABLE sessions (
    id          TEXT PRIMARY KEY,
    model_id    TEXT NOT NULL,
    title       TEXT NOT NULL,
    metadata    TEXT NOT NULL DEFAULT '{}',
    created_at  INTEGER NOT NULL,
    updated_at  INTEGER NOT NULL
);

CREATE TABLE messages (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id        TEXT NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
    role              TEXT NOT NULL,
    content           TEXT NOT NULL,
    token_count       INTEGER,
    created_at        INTEGER NOT NULL,
    status            TEXT NOT NULL DEFAULT 'complete',
    model_id          TEXT,
    device_id         TEXT,
    prompt_tokens     INTEGER,
    completion_tokens INTEGER,
    finish_reason     TEXT,
    error             TEXT
);

CREATE INDEX messages_by_session ON messages(session_id, id);
CREATE INDEX sessions_by_updated ON sessions(updated_at DESC, id DESC);

-- Responses API objects cached locally (`store: true` or bridged upstreams)
-- plus the upstream provider hint used to route GET/DELETE /v1/responses/{id}.
CREATE TABLE stored_responses (
    id               TEXT PRIMARY KEY,
    model            TEXT NOT NULL,
    status           TEXT NOT NULL,
    body             TEXT NOT NULL,
    input_items      TEXT NOT NULL DEFAULT '[]',
    context_messages TEXT NOT NULL DEFAULT '[]',
    provider         TEXT NOT NULL DEFAULT '',
    upstream_id      TEXT NOT NULL DEFAULT '',
    created_at       INTEGER NOT NULL
);

CREATE INDEX idx_stored_responses_created ON stored_responses(created_at);
