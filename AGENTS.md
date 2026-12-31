# AGENTS.md — Bicycle 开发与协作指南

本文档为 AI Agent 与开发者提供仓库结构、架构不变量、常用命令与常见踩坑点。系统架构详见 [ARCHITECTURE.md](ARCHITECTURE.md)。

---

## 1. 目录结构

- **`core/`** — 独立 Cargo workspace：推理路由、Worker 与协议核心（无 GUI）
  - `core/crates/protocol/`：gRPC Protobuf 定义、OpenAI / Anthropic 协议类型、清单、TLS 工具、版本与错误码
  - `core/crates/llama-sys/`：`third_party/llama.cpp` 的 CMake 构建与 `bindgen` 原始 FFI 绑定
  - `core/crates/worker-core/`：平台无关的 Worker 核心（会话、同步、存储/LRU、状态机、队列、`Engine` trait）
  - `core/crates/worker-llama/`：基于 `llama-sys` 的 `Engine` 实现与 `minijinja` 聊天模板
  - `core/crates/worker-android/`：Android JNI 桥接（导出 `libbicycle_worker_android.so`）
  - `core/crates/local-worker/`：PC Local Worker 独立进程（`bicycle-local-worker` bin）：复用 `worker-core` + `worker-llama`，经回环 gRPC 连接 Router；默认仅嵌入模型，`--all-models`/配置可作完整本机 Worker
  - `core/crates/router/`：PC 推理路由与模型中转控制面（分层结构：`state.rs`、`server.rs`、`db.rs`、`control/{access,models,nodes}`、`inference/`、`conversations/`（仅 `/v1` 会话历史）与薄 HTTP 层 `api/{v1,control,public,server}`；只依赖 `bicycle-protocol` 与纯路由/中转依赖，不依赖 `bicycle-llm`/`bicycle-agent`/`bicycle-kb`/`worker-llama`，默认构建不编译 `llama.cpp`）
- **`desktop/`** — Tauri v2 桌面壳（`src-tauri/`）+ React 19 / TypeScript / Vite 7 前端（`src/`，包管理器 `pnpm`），以及独立 Cargo workspace 中的上层产品 crate
  - `desktop/crates/llm/`：独立 LLM/agent 核心（`bicycle-llm` lib + CLI/TUI bin：provider 客户端、上下文预算、MCP 客户端、小模型工具循环）
  - `desktop/crates/kb/`：独立知识库核心（`bicycle-kb`：分块、SQLite `kb.db` 向量/BM25 混合检索、带引用 RAG 编排）；默认仅依赖 `core/crates/protocol`，可选 `service` feature 提供 PC 知识库 HTTP 服务（`bicycle-kb-service` bin、`/control/kb/*`、`/v1/kb/query` 与 Router `/v1` HTTP host）
  - `desktop/crates/agent/`：PC 客户端 Agent 服务（`bicycle-agent` lib + bin）：桌面会话/消息、Agent 档案、工作区沙箱、工具与上下文编排、独立 `agent.db` 与独立 Agent token；只通过 HTTP `/v1` 调用 Router，不依赖 Router 内部模块
- **`android/`** — Gradle + Kotlin / Jetpack Compose Android Worker 应用（含独立 `:llm` 进程与 AIDL 接口）；通过相对路径编译 `core/` 中的 JNI 库
- **`core/examples/`**：Router 与 Local Worker 配置模板，以及 OpenAI 兼容 `/v1` 调用示例
- **`desktop/evals/`**：私有知识库评测语料与数据集（`desktop/evals/kb/`）
- **`desktop/examples/`**：Agent / KB 配置模板与调用示例
- **`docs/`**：开发环境、协议、HTTP API、会话、知识库、Agent、Android App 与 `llama.cpp` 等专题文档
- **`branding/`**：品牌 SVG 与应用图标资源
- **`third_party/llama.cpp/`**：未入库；缺失时由 `core/crates/llama-sys/build.rs` 自动 shallow clone 固定标签 `v1.2.0`（可用 `BICYCLE_LLAMA_CPP_DIR` 指定本地路径）

---

## 2. 架构边界与不变量（Invariants）

改动代码时必须遵守以下约束：

1. **目录分层**：`core/` 保持纯 Rust 无 GUI；`desktop/` 承载 Tauri/React 与上层产品 crate（`desktop/crates/llm` 可含 CLI/TUI）；`android/` 承载 Android GUI 与操作系统集成。`core/` 不得依赖 `desktop/` 或 `android/`。
2. **依赖底座**：`core/crates/protocol` 与 `core/crates/llama-sys` 不得依赖任何其他内部 crate；`desktop/crates/llm` 仅依赖 `core/crates/protocol`；`desktop/crates/kb` 默认特性仅依赖 `core/crates/protocol`，HTTP/PC 服务能力放在可选 `service` feature 中。
3. **极薄桌面壳**：`desktop/src-tauri/src/main.rs` 仅负责加载配置、拉起 `bicycle-router` / `bicycle-agent` / `bicycle-kb-service` 并 spawn 独立 `bicycle-local-worker` 子进程，以及暴露 `router_access`、`agent_access`、`kb_access` 与 `pick_directory` IPC。**禁止**将路由端、Agent 或 KB 业务逻辑写入 `desktop/src-tauri`。前端 `desktop/src/api.ts` 按服务拆分 Router / Agent / KB endpoint 与令牌，并保留纯浏览器开发时的 `localStorage` 回退。
4. **单一 Worker 链路**：PC Local Worker（`core/crates/local-worker`，独立进程 `bicycle-local-worker`）必须复用 `worker-core` + `worker-llama` 并经回环 gRPC 连接 Router，与手机 Worker 走同一协议，不要新增第二套推理路径；Router 不得默认依赖或内嵌 `worker-core`/`worker-llama`/`llama.cpp`。
5. **三层鉴权隔离与本地服务独立令牌**：`/v1/*`（API Key）、Router `/control/*`（配对令牌）与 `/models/*` 及 gRPC（设备 Token）三类凭证严格隔离、互不复用；`api_keys.json` 的 `require_auth` 一旦置位，不得回退到开放模式。Agent 与 KB 服务各自使用独立 token（`agent-token.json` / `kb-token.json` 或运行时注入）；桌面启动器用 runtime-only `/v1` key 让本地服务调用 Router，该 key 只在内存中验证、不落盘。
6. **分词与模板留在 Worker 侧**：tokenizer 与聊天模板位于 GGUF 内，由 `core/crates/worker-llama` 处理；不要在 `core/crates/router` 引入 tokenizer 依赖。
7. **薄 HTTP handler 与增量迁移**：`core/crates/router/src/api/`、`desktop/crates/agent/src/api/` 与 `desktop/crates/kb/src/server/api/` 的 HTTP handler 仅做传输适配，委托领域服务处理，不直接操作 `worker_link`；SQLite 迁移通过内嵌 `sqlx::migrate!`（`core/crates/router/migrations/app` 管理 `sessions.db`，`desktop/crates/agent/migrations/agent` 管理 `agent.db`，`desktop/crates/kb/migrations` 管理 `kb.db`）执行，且只增不破坏旧库。
8. **Router / 本地服务边界**：`core/crates/router` 不得依赖 `bicycle-llm`、`bicycle-agent`、`bicycle-kb` 或 `worker-llama`，不得承载 Agent 会话/档案/工作区/KB/本地推理业务；`desktop/crates/agent`、`desktop/crates/kb`（`service`）与 `desktop/crates/llm` 不得依赖 Router 内部模块（`AppState`、`Scheduler`、`worker_link`、`chat::dispatch_chat`），只能通过标准 HTTP `/v1` 调用 Router；内部扩展只使用可忽略的可选 HTTP 头（`x-bicycle-affinity`、placement 响应头、grammar 头）。

---

## 3. 常用开发、编译与测试命令

### Core Rust Workspace（`core/` 目录执行）

```bash
cd core
cargo check --workspace          # 快速类型与构建脚本检查
cargo build --workspace          # 完整编译 core workspace
cargo test --workspace           # 全量单元与集成测试
cargo run -p bicycle-router      # 无头启动 PC Router（默认数据目录 ~/.bicycle）
cargo run -p bicycle-local-worker # 独立启动 PC Local Worker（连接 router_grpc_url）
```

### Desktop Rust Workspace（`desktop/` 目录执行）

```bash
cd desktop
cargo check --workspace
cargo test --workspace
cargo run -p bicycle-agent       # 独立启动 PC Agent 服务（需配置 router_url/router_api_key）
cargo run -p bicycle-kb --features service --bin bicycle-kb-service # 独立启动 PC 知识库服务（需配置 router_url/router_api_key）
```

单包测试与真实模型测试：

```bash
cd core && cargo test -p bicycle-protocol
cd desktop && cargo test -p bicycle-llm
cd desktop && cargo test -p bicycle-kb
cd core && cargo test -p bicycle-router
cd desktop && cargo test -p bicycle-agent
cd desktop && cargo test -p bicycle-kb --features service
cd core && cargo test -p bicycle-local-worker
cd core && BICYCLE_TEST_MODEL=/path/to/model.gguf cargo test -p bicycle-worker-llama --test real_model
```

### PC 桌面端（`desktop/`）

依赖与脚本以 `pnpm`（`pnpm-lock.yaml` 与 `tauri.conf.json`）为准，**不要混用 `npm` 与 `pnpm`**。

```bash
pnpm --dir desktop run build   # tsc && vite build
cd desktop && pnpm dev         # 纯浏览器调前端（localhost:1420）
cd desktop && pnpm tauri dev   # Tauri 窗口 + Vite HMR
```

### Android 端（`android/`）

环境要求：JDK 17+、Android SDK 36、NDK `28.2.13676358`（macOS/Linux 用 `./android/gradlew`，Windows 用 `gradlew.bat`）。

```bash
./android/gradlew -p android :app:testDebugUnitTest
./android/gradlew -p android :app:assembleDebug -PskipRust=true   # 仅编 Kotlin/Compose
./android/gradlew -p android :app:assembleDebug                  # 完整 APK（默认 arm64-v8a）
./android/gradlew -p android :app:assembleDebug -PrustAbis=x86_64
./android/gradlew -p android :app:assembleDebug -Pvulkan=true
```

---

## 4. 高频踩坑点（Gotchas）

- **gRPC `Connect` 命名冲突**：`core/crates/protocol/proto/bicycle/v1/worker.proto` 只暴露单条双向流 `Router.Connect`。`core/crates/protocol/Cargo.toml` 刻意对 `tonic-prost-build` 设置 `default-features = false` 关闭 transport codegen，否则生成的客户端 `connect` 会与 `Connect` RPC 冲突。
- **协议兼容与版本门禁**：字段遵循只增不改；修改或新增需要严格对端支持的语义时同步提升 `core/crates/protocol/src/version.rs` 中的 `PROTOCOL_VERSION`（当前为 `2`）。改动 OpenAI / Anthropic 线格式后，务必跑通 `core/crates/protocol/tests/`（基于 `async-openai` 与 `async-anthropic`）及 `core/crates/router/tests/`。
- **桌面端包管理器**：`desktop/src-tauri/tauri.conf.json` 使用 `pnpm` 作为 `beforeDevCommand` / `beforeBuildCommand`，请始终使用 `pnpm`（`pnpm-lock.yaml`），避免混用 `npm`。
- **Android JNI 符号绑定**：`android/app/src/main/java/dev/bicycle/app/NativeWorker.kt` 和 `NativeEngine.kt` 必须留在根包 `dev.bicycle.app`，其包名与方法签名直接对应 `core/crates/worker-android` 的 JNI 导出符号，重命名或挪包必须双端同步修改。
- **Android 多进程与 AIDL**：`LlmService` 运行在 `android:process=":llm"`，跨进程契约位于 `android/app/src/main/aidl/dev/bicycle/app/worker/`（`ILlmService.aidl`、`ILlmCallback.aidl`）。
- **Gradle `repoRoot` 路径深度**：`android/app/build.gradle.kts` 通过 `rootProject.projectDir.parentFile` 定位仓库根目录，并在 `core/` 下调用 `cargo build`。如再调整 `android` 目录层级，必须同步更新该行与根目录 `.gitignore`。
- **TLS 提供方与 HTTP 传输模式**：全工作区统一使用 `rustls` + `ring` 作为唯一加密后端；`:8443` HTTP 面默认为局域网明文（可通过 `http_tls = true` 启用自签证书 TLS），`:8444` gRPC 面强制自签 TLS + 证书指纹固定。
- **运行时数据目录**：PC 默认 `~/.bicycle`（可用 `BICYCLE_HOME` 覆盖）；Android 模型默认存储于 `/sdcard/Bicycle/models`（API 30+ 无“所有文件访问”权限时回退应用外部目录）。
- **已移除的 crate**：`llama-server-sys` 已从仓库和工作区移除，请勿重新引用。

---

## 5. 代码与提交规范

- **Rust 工具链**：Edition 2024，MSRV 1.94.1；跨 crate 共享依赖分别在 `core/Cargo.toml` 与 `desktop/Cargo.toml` 的 `[workspace.dependencies]` 中声明。
- **Commit 规范**：遵循 Conventional Commits，例如 `feat(router): ...`、`fix(android): ...`、`refactor: ...`。
- **严禁提交**：`third_party/llama.cpp/`、`*.gguf`、`android/local.properties`、`android/keystore/`、`android/keystore.properties`。
- **不要自行修改自动 CI**：未经明确要求，不得修改 `.github/workflows/` 下的 CI 工作流文件；如需调整 CI，先提出方案并等待确认。
- **变更验证**：
  - 修改 `core/` Rust 代码后在 `core/` 运行 `cargo test --workspace`（或至少覆盖受影响 crate）与 `cargo check --workspace`。
  - 修改 `desktop/` Rust 代码后在 `desktop/` 运行对应的 `cargo test --workspace` 与 `cargo check --workspace`。
  - 修改 `desktop/src/` 后运行 `pnpm --dir desktop run build`。
  - 修改 `android/` 后在具备 JDK/SDK 的环境运行 `:app:testDebugUnitTest` 与 `:app:assembleDebug`；若环境缺少 JDK/SDK，在回复中明确说明仅做了静态复核。

---

## 6. 文档入口

- 系统架构总览：[ARCHITECTURE.md](ARCHITECTURE.md)
- 用户指南与配置：[README.md](README.md)
- 开发环境搭建：[docs/development.md](docs/development.md)
- 专题设计与拆分：[docs/http-api.md](docs/http-api.md)、[docs/worker-protocol.md](docs/worker-protocol.md)、[docs/chat-sessions.md](docs/chat-sessions.md)、[docs/kb-assistant.md](docs/kb-assistant.md)、[docs/llm-agent.md](docs/llm-agent.md)、[docs/router-agent-split.md](docs/router-agent-split.md)、[docs/model-lifecycle.md](docs/model-lifecycle.md)、[docs/android-app.md](docs/android-app.md)、[docs/llama-cpp.md](docs/llama-cpp.md)、[docs/roadmap.md](docs/roadmap.md)
