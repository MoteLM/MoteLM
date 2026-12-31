//! Shared SQLite pool setup and embedded migration runners.

use std::{path::Path, path::PathBuf, str::FromStr, time::Duration};

use sqlx::{
    Connection, Row, SqliteConnection, SqlitePool,
    migrate::Migrator,
    sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePoolOptions, SqliteSynchronous},
};

/// Migrations for `sessions.db` (Router `/v1` conversations and stored
/// Responses API objects).
pub(crate) static SESSIONS_MIGRATOR: Migrator = sqlx::migrate!("./migrations/app");

/// Remove a pre-split Router database that still carries Agent tables or
/// columns. The Router/Agent/KB split is a breaking schema change; old Router
/// data is intentionally discarded instead of migrated.
pub(crate) async fn reset_legacy_database(path: &Path) -> Result<bool, sqlx::Error> {
    if !path.exists() {
        return Ok(false);
    }
    let options = SqliteConnectOptions::new()
        .filename(path)
        .create_if_missing(false)
        .busy_timeout(Duration::from_secs(5));
    let mut conn = SqliteConnection::connect_with(&options).await?;
    let tables: Vec<String> =
        sqlx::query_scalar("SELECT name FROM sqlite_master WHERE type = 'table'")
            .fetch_all(&mut conn)
            .await?;
    let has_legacy_table = tables
        .iter()
        .any(|table| matches!(table.as_str(), "tool_audit" | "workspace_roots" | "agents"));
    let has_sessions = tables.iter().any(|table| table == "sessions");
    let has_clean_schema = tables.iter().any(|table| table == "stored_responses");
    let mut legacy = has_legacy_table || (has_sessions && !has_clean_schema);

    if !legacy {
        for (table, column) in [("sessions", "agent_id"), ("messages", "tool_trace")] {
            if !tables.iter().any(|name| name == table) {
                continue;
            }
            let rows = sqlx::query(&format!("PRAGMA table_info({table})"))
                .fetch_all(&mut conn)
                .await?;
            for row in rows {
                let name: String = row.try_get("name")?;
                if name == column {
                    legacy = true;
                }
            }
        }
    }
    let _ = conn.close().await;

    if legacy {
        for suffix in ["", "-wal", "-shm"] {
            let file = PathBuf::from(format!("{}{suffix}", path.display()));
            if file.exists() {
                std::fs::remove_file(file)?;
            }
        }
    }
    Ok(legacy)
}

/// File-backed pool with the project's standard pragmas (WAL, foreign keys,
/// normal sync, 5 s busy timeout).
pub(crate) async fn connect_pool(
    path: &Path,
    max_connections: u32,
) -> Result<SqlitePool, sqlx::Error> {
    let options = SqliteConnectOptions::new()
        .filename(path)
        .create_if_missing(true)
        .journal_mode(SqliteJournalMode::Wal)
        .synchronous(SqliteSynchronous::Normal)
        .busy_timeout(Duration::from_secs(5))
        .foreign_keys(true);
    SqlitePoolOptions::new()
        .max_connections(max_connections)
        .connect_with(options)
        .await
}

/// Ephemeral pool for tests. One connection: every `:memory:` connection is a
/// separate database.
pub(crate) async fn in_memory_pool() -> Result<SqlitePool, sqlx::Error> {
    let options = SqliteConnectOptions::from_str("sqlite::memory:")?.foreign_keys(true);
    SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(options)
        .await
}
