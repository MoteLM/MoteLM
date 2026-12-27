-- Agent desktop service database (`agent.db`): console sessions/messages,
-- agent profiles, workspace roots and tool audit history.

CREATE TABLE meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

CREATE TABLE sessions (
    id          TEXT PRIMARY KEY,
    model_id    TEXT NOT NULL,
    title       TEXT NOT NULL,
    metadata    TEXT NOT NULL DEFAULT '{}',
    agent_id    TEXT,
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
    error             TEXT,
    tool_trace        TEXT
);

CREATE INDEX messages_by_session ON messages(session_id, id);
CREATE INDEX sessions_by_updated ON sessions(updated_at DESC, id DESC);

CREATE TABLE workspace_roots (
    path       TEXT PRIMARY KEY,
    created_at INTEGER NOT NULL
);

CREATE TABLE agents (
    id              TEXT PRIMARY KEY,
    name            TEXT NOT NULL,
    description     TEXT NOT NULL DEFAULT '',
    system_prompt   TEXT NOT NULL DEFAULT '',
    model_id        TEXT,
    allowed_tools   TEXT NOT NULL DEFAULT '[]',
    denied_tools    TEXT NOT NULL DEFAULT '[]',
    max_tool_rounds INTEGER NOT NULL DEFAULT 4,
    created_at      INTEGER NOT NULL,
    updated_at      INTEGER NOT NULL
);

-- Plain assistant: no tools, the historical behavior.
INSERT INTO agents
    (id, name, description, system_prompt, model_id,
     allowed_tools, denied_tools, max_tool_rounds, created_at, updated_at)
VALUES
    ('default', '默认助手', '普通对话，不执行工具', '', NULL,
     '[]', '[]', 0,
     CAST(strftime('%s', 'now') AS INTEGER) * 1000,
     CAST(strftime('%s', 'now') AS INTEGER) * 1000);

-- Tool-capable assistant: may read workspace files, query the knowledge base
-- and call any connected MCP tool.
INSERT INTO agents
    (id, name, description, system_prompt, model_id,
     allowed_tools, denied_tools, max_tool_rounds, created_at, updated_at)
VALUES
    ('tools', '工具助手', '可读取工作区文件、检索知识库并调用 MCP 工具', '', NULL,
     '["*"]', '[]', 4,
     CAST(strftime('%s', 'now') AS INTEGER) * 1000,
     CAST(strftime('%s', 'now') AS INTEGER) * 1000);

CREATE TABLE tool_audit (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    tool        TEXT NOT NULL,
    arguments   TEXT NOT NULL,
    ok          INTEGER NOT NULL,
    outcome     TEXT NOT NULL,
    elapsed_ms  INTEGER NOT NULL,
    session_id  TEXT,
    created_at  INTEGER NOT NULL
);

CREATE INDEX tool_audit_by_time ON tool_audit(created_at DESC, id DESC);
