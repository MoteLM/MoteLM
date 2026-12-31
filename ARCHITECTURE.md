# Bicycle 架构总览

> 本文档描述仓库**当前实际落地**的架构、目录分层、运行时进程模型、通信协议与核心数据流（已拆分为可独立构建的 `core/`、`desktop/`、`android/` 三个顶层项目，并已合入 `router` 分层重构与独立 PC 客户端服务拆分：`bicycle-agent`、`bicycle-kb-service`、`bicycle-local-worker`）。模型生命周期与温控策略见 [docs/model-lifecycle.md](docs/model-lifecycle.md)，硬件估算与 V2/V3 演进路线见 [docs/roadmap.md](docs/roadmap.md)。

---

## 1. 概述与核心设计原则

**Bicycle** 是一个局域网内自托管的大模型推理系统：把 Android 手机作为大模型推理节点（Worker），由 PC 路由端（Router）统一管理、同步模型和调度请求，并对外提供 OpenAI / Anthropic 兼容的 HTTP 推理服务与私有知识库问答能力（PC 无独立显卡也可用）。

四大核心设计原则：

1. **控制面与数据面分离**：PC 负责模型仓库、设备发现、配对鉴权、请求调度、知识库与会话历史持久化；Worker（Android 手机或 PC 本机 Worker / 本地嵌入节点）负责模型加载、分词/聊天模板渲染与推理计算。
2. **协议先行且前后端解耦**：两端通过强类型 gRPC 双向长流通信；PC 桌面前端与 Router 通过标准 HTTP API 通信，`core/crates/router` 可完全脱离桌面端无头运行。
3. **把手机当不可靠节点**：任何手机操作都可能因锁屏、杀后台、断网、过热或 OOM 失败；PC 端持久化全部历史（SQLite `sessions.db`）与知识库（SQLite `kb.db`），手机仅持临时 KV 缓存，并配备心跳超时、指数退避重连与结构化错误帧。
4. **Android 推理进程隔离**：手机端将 `llama.cpp` 推理隔离在独立 `:llm` 进程中，native 崩溃或 OOM 不会拖垮主进程与下载服务，卸载模型时可彻底归还内存。

---

## 2. 代码仓库分层与模块依赖

仓库按职责拆分为三个可独立构建的顶层项目：**`core/`**（纯 Rust 核心引擎、协议与桥接，全部无 GUI）、**`desktop/`**（Tauri/React 控制台与上层产品 crate；`desktop/crates/llm` 含 CLI/TUI）与 **`android/`**（Android Worker 应用）。`desktop/` 目前通过 path 依赖使用 `core/` 中的 `protocol` 与 `router`；`android/` 通过相对路径编译 `core/` 中的 JNI 库。`core/` 不依赖 `desktop/` 或 `android/`。

### 2.1 内部目录依赖图

```
          [PC 桌面端]                              [Android 手机端]
         desktop                                android
               │                                           │ (Gradle 构建为 .so)
               ▼                                           ▼
     desktop/src-tauri                          core/crates/worker-android
          │    │    │                                      │
  ┌───────┘    │    └───────────────┐          ┌───────────┤
  ▼            ▼                    ▼          ▼           │
desktop/crates/agent  desktop/crates/kb   core/crates/worker-llama
  │                    │                    │          │
  ▼                    │                    ▼          ▼
desktop/crates/llm     │           core/crates/llama-sys  core/crates/worker-core
  │                    │                    │          │
  │                    │                    ▼          │
  │                    │          third_party/llama.cpp│
  │                    │                               │
  └────────────────────┴──────────► core/crates/protocol ◄──────┘
               │
               └──────── path 依赖 ──► core/crates/router
```

### 2.2 各目录职责速查

| 目录 | 语言 / 技术栈 | 职责 |
|---|---|---|
| `core/crates/protocol` | Rust / Protobuf (`prost`, `tonic`) | 最底层共享底座（无内部依赖）：gRPC `worker.proto`（`PROTOCOL_VERSION = 2`）、OpenAI（`async-openai` 0.43）/ Anthropic（`anthropic` 0.5）线格式与共享类型、模型清单（`MANIFEST_SCHEMA_VERSION = 1`）、配对/TLS 证书工具、状态枚举、错误码，以及共享工具协议、GBNF grammar、token 预算与沙箱工作区工具 |
| `core/crates/llama-sys` | Rust / CMake / `bindgen` | 最底层 FFI 底座（无内部依赖）：`third_party/llama.cpp`（固定 `v1.2.0`，按需 shallow clone）的原始绑定，支持 CPU、Vulkan 与 macOS Metal |
| `desktop/crates/llm` | Rust / `tokio` / `ratatui` / `rmcp` | 独立 LLM/agent 核心（`bicycle-llm` lib + CLI/TUI bin，仅依赖 `core/crates/protocol`）：OpenAI / Anthropic provider 客户端、上下文预算与压缩、MCP 客户端、小模型工具循环、可选 SQLite `store` feature（供 `bicycle-agent` 管理 Agent 档案） |
| `desktop/crates/kb` | Rust / `sqlx`（可选 `service`：`axum`/`reqwest`） | 知识库核心与可选 PC 服务：默认仅依赖 `core/crates/protocol`，提供文档分块、SQLite（`kb.db`）向量/BM25 混合检索、带引用 RAG 编排；`service` feature 增加 `bicycle-kb-service` 二进制、独立 KB token、`/control/kb/*` 与 `/v1/kb/query`，通过 Router HTTP `/v1` 调用模型 |
| `core/crates/worker-core` | Rust / `tokio` / `tonic` | 平台无关的 Worker 核心：gRPC 会话与自动重连、HTTP Range 模型同步与 SHA-256 校验、存储配额与 LRU 淘汰、模型加载/切换/卸载状态机、请求队列与 `Engine` 抽象 |
| `core/crates/worker-llama` | Rust / `minijinja` | 基于 `llama-sys` 实现 `worker-core` 的 `Engine` trait：GGUF 加载、mmap、聊天模板渲染、流式生成、取消与 Embedding |
| `core/crates/worker-android` | Rust / `jni` (`cdylib`) | Android JNI 胶水层，将 `worker-core` 与 `worker-llama` 导出为 `libbicycle_worker_android.so`，并提供跨进程引擎适配（`engine_service.rs` / `remote_engine.rs`） |
| `core/crates/router` | Rust / `axum` / `tonic` / `sqlx` | PC 推理路由与模型中转控制面（可独立无头运行）：`state.rs`（`AppState`）、`server.rs`（组合根）、`db.rs`（`sqlx::migrate!`）、`control/{access,models,nodes}`、`inference/`（含 `routing.rs`、`grammar.rs`、`tools.rs`、`upstream/`、`embeddings.rs`）、`conversations/`（仅 `/v1` 会话历史与单飞锁）与薄 HTTP 层 `api/{v1,control,public,server}`。只依赖 `bicycle-protocol` 及 axum/tonic/sqlx/reqwest/TLS/发现等纯路由与中转能力，不依赖 `bicycle-llm`/`bicycle-agent`/`bicycle-kb`/`worker-llama`，默认构建不编译 `llama.cpp` |
| `core/crates/local-worker` | Rust / `worker-core` / `worker-llama` | PC Local Worker 独立进程（`bicycle-local-worker` bin）：复用真实 worker gRPC 协议与会话栈，默认仅上报已下载的嵌入模型（`embedding_only`），也可配置为完整本机聊天 Worker；不再编入 Router 默认构建 |
| `desktop/crates/agent` | Rust / `axum` / `bicycle-llm` / `sqlx` | PC 客户端 Agent 服务（`bicycle-agent` lib + bin，独立 token 仅监听回环）：桌面会话/消息（独立 `agent.db`，不导入旧 Router 数据）、Agent 档案、工作区沙箱、工具/上下文编排与 `/control/{sessions,agents,workspace}*` API；通过 HTTP `/v1/chat/completions` 调用 Router，携带 `x-request-id` 与 `x-bicycle-affinity` |
| `desktop` | Tauri v2 + React 19 + TypeScript + Vite 7 + `pnpm` | PC 桌面控制台：`src-tauri` 为极薄外壳，启动时拉起 `bicycle-router`、`bicycle-agent`、`bicycle-kb-service` 并 spawn 独立 `bicycle-local-worker` 子进程，暴露 `router_access`、`agent_access`、`kb_access` 与 `pick_directory` IPC；`src/` 为管理前端，按服务拆分 Router / Agent / KB endpoint 与令牌（纯浏览器开发回退 `localStorage`） |
| `android` | Kotlin + Jetpack Compose + Gradle | Android Worker 应用：Compose 界面、扫码配对、前台常驻服务（`WorkerService`）、系统 NSD 发现、仓库浏览与同步队列，以及通过 AIDL 隔离托管的 `:llm` 推理进程 |
| `desktop/evals/` | Markdown / JSON | 私有知识库评测语料与评测集（`desktop/evals/kb/`） |
| `core/examples/` | TOML / Python | Router 与 Local Worker 配置，以及 OpenAI 兼容 `/v1` 调用示例 |
| `desktop/examples/` | TOML / Python | Agent / KB 配置与调用示例 |

---

## 3. 运行时拓扑与进程模型

### 3.1 逻辑拓扑

```
                         [ 互联网模型源 ]
                     (Hugging Face / 国内镜像)
                                │
                                │ HTTPS 下载（仅 PC 下载一次）
                                ▼
  [ 外部 AI 客户端 ]                                    [ PC 管理前端 ]
  (OpenAI / Anthropic SDK、                             (桌面控制台 Web UI)
   Claude Code、脚本)                                          │
          │                                                    │
          │ HTTP + JSON / SSE                                  │ HTTP + JSON / SSE
          │ :8443 (/v1/*, API Key)                             │ :8443 (/control/*, 配对令牌)
          └───────────────────────┐   ┌────────────────────────┘
                                  ▼   ▼
                  ┌───────────────────────────────────┐
                  │           PC Router 核心           │
                  │  • HTTP API / 会话(sessions.db)    │
                  │  • 私有知识库 (kb.db, bicycle-kb)  │
                  │  • 设备注册表 & 请求调度器         │
                  │  • 模型仓库 & Range 文件服务       │
                  │  • mDNS / UDP 局域网广播           │
                  └──────┬──────────▲──────────┬──────┘
                         │          │          │
        ┌────────────────┘          │          └────────────────┐
        │ 本机回环 gRPC :8444        │                           │
        │ (local-embeddings 默认；   │  局域网 (LAN)              │
        │  local-worker 可选)        │                           │
        ▼                           │                           │
 ┌──────────────┐    ┌──────────────┴──────────────┐            │
 │ PC 本机节点   │    │ ① 控制/推理: 手机主动拨号    │            │
 │ (llama.cpp)  │    │    gRPC over TLS (:8444)    │            │
 └──────────────┘    │    单条双向长连接            │            │
                     │                             │            │
                     │ ② 模型分发: 手机拉取 GGUF    │            │
                     │    HTTP Range (:8443)       │            │
                     │                             │            │
                     │ ③ 服务发现: PC 广播地址      │            │
                     │    mDNS(:5353) / UDP(:37020)│            │
                     └──────────────┬──────────────┘            │
                                    │                           │
                     ┌──────────────┴──────────────┐            │ (多台手机时
                     ▼                             ▼            │  同样接入)
      ┌─────────────────────────────┐  ┌─────────────────────────────┐
      │      Android 手机 #1         │  │      Android 手机 #2 ...     │
      │                             │  │                             │
      │  [App 主进程]               │  │  [App 主进程]               │
      │   UI + 前台服务(worker-core) │  │   UI + 前台服务(worker-core) │
      │         ▲                   │  │         ▲                   │
      │         │ AIDL / Binder     │  │         │ AIDL / Binder     │
      │         ▼                   │  │         ▼                   │
      │  [:llm 推理进程]            │  │  [:llm 推理进程]            │
      │   llama.cpp (CPU/Vulkan)    │  │   llama.cpp (CPU/Vulkan)    │
      └─────────────────────────────┘  └─────────────────────────────┘
```

### 3.2 真实操作系统进程

- **PC 端：1 个主进程**
  - **桌面模式**：Tauri 应用（`desktop/src-tauri/src/main.rs`）启动时在**同一进程内**先拉起 `bicycle-router`，取得实际监听端口后拉起 `bicycle-agent` 与 `bicycle-kb-service`（两者只通过回环 HTTP `/v1` 调用 Router，使用 runtime-only API key），并以独立子进程 spawn `bicycle-local-worker`（附带系统 WebView 渲染进程显示 React 页面）。
  - **无头模式**：直接运行 `bicycle-router` 可执行文件，仅 1 个后台进程。
  - **PC Local Worker（独立进程）**：`bicycle-local-worker` 可执行文件以独立进程运行，经回环 gRPC `:8444` 按与手机 Worker 相同的协议连接 Router，直接读取 PC 仓库中的 GGUF 文件；默认 `embedding_only = true` 仅上报已下载的嵌入模型，配置 `--all-models` / `embedding_only = false` 时也作为完整本机聊天 Worker。Router 不再在默认构建或进程内启动 llama.cpp。
- **Android 端：每台手机 2 个进程**（见 `android/app/src/main/AndroidManifest.xml`）
  - **主进程 `dev.bicycle.app`**：托管 Compose UI 与前台常驻服务 `WorkerService`（通过 JNI 运行 `worker-core`）。
  - **推理进程 `dev.bicycle.app:llm`**：托管 `LlmService`（`android:process=":llm"`，通过 JNI 运行 `llama.cpp`）。卸载模型或发生 native 崩溃/OOM 时仅影响 `:llm` 进程。

---

## 4. 通信协议与安全边界

### 4.1 通信链路一览

| 通信双方 | 协议 / 传输 | 端口 / 方式 | 用途 | 鉴权与加密 |
|---|---|---|---|---|
| 外部客户端 ↔ PC Router | HTTP + JSON / SSE | `:8443`（`/v1/*`） | OpenAI 兼容（`models`、`chat/completions`、`completions`、`responses/*`、`embeddings`、`conversations`）与 Anthropic 兼容（`messages`、`messages/count_tokens`）；请求/响应类型直接使用 `async-openai` 0.43 与 `anthropic` 0.5 SDK | API Key（`sk-bicycle-…`）；默认局域网明文 HTTP，可选 `http_tls = true` 复用自签证书 |
| PC 管理前端 ↔ PC Router | Tauri IPC + HTTP + JSON / SSE | 本机 IPC + `:8443`（Router `/control/*`、`/v1/*`） | 启动时通过 `router_access` 取 Router 端口与配对令牌（纯浏览器开发回退 `localStorage`），`pick_directory` 选择工作目录；概览、设备/Worker、模型仓库/下载、配对、API Key、KB 与 Router 日志走 Router HTTP | 配对令牌（`pairing.json`） / API Key（`/v1`） |
| PC 管理前端 ↔ PC Agent | Tauri IPC + HTTP + JSON / SSE | 本机回环动态端口（Agent `/control/*`） | 启动时通过 `agent_access` 取 Agent 端口与独立 Agent token（纯浏览器开发回退 `bicycle.agentEndpoint` / `bicycle.agentToken`）；桌面会话/消息流、Agent 档案、工作区文件全部走 Agent HTTP | 独立 Agent token（`agent-token.json`） |
| PC 管理前端 ↔ PC KB 服务 | Tauri IPC + HTTP + JSON / SSE | 本机回环动态端口（KB `/control/kb/*`、`/v1/kb/query`） | 启动时通过 `kb_access` 取 KB 端口与独立 KB token（纯浏览器开发回退 `bicycle.kbEndpoint` / `bicycle.kbToken`）；知识库集合、文档、检索与引用问答全部走 KB 服务 HTTP | 独立 KB token（`kb-token.json`） |
| PC Agent ↔ PC Router | HTTP + JSON / SSE | 回环 `/v1/chat/completions` | Agent 以无状态完整消息历史调用模型中转；携带 `x-request-id` 贯穿 trace 链路与 `x-bicycle-affinity` 绑定调度/KV 亲和（不写 Router `sessions.db`）；Router 返回 placement 响应头 | Router API Key（桌面启动器注入的 runtime-only key，不落盘） |
| Worker ↔ PC Router（控制/推理） | gRPC（Protobuf over HTTP/2） | `:8444`（Worker 主动拨号） | 单条双向流 `Router.Connect` 多路复用握手、心跳、状态、同步/加载/切换、流式生成、取消、Embedding 与仓库清单（`request_id` + `seq` 关联） | TLS + 自签证书指纹固定（pinning）+ 设备 Token / 配对 secret |
| Worker ↔ PC Router（大文件） | HTTP Range | `:8443`（`/models/*`） | GGUF 模型权重断点续传下载与仓库列表查询 | 设备 Token（或带权限 API Key / auth token）；SHA-256 校验 |
| 局域网服务发现 | mDNS + UDP 广播 | UDP `5353` / `37020` | PC 广播 `_bicycle-router._tcp.local.`，手机 NSD 监听；mDNS 被屏蔽时用 UDP `37020` 广播兜底 | 仅作地址线索，永不建立信任 |
| 手机主进程 ↔ `:llm` 进程 | Android AIDL / Binder | 本机跨进程 IPC | `ILlmService` 下发加载/卸载/预热/生成/停止；`ILlmCallback` 通过 `oneway` 回调流式吐 token | `exported=false` 进程隔离 |
| Android Kotlin ↔ Rust | JNI | 进程内函数调用 | `NativeWorker`（主进程 → `worker-core`）与 `NativeEngine`（`:llm` 进程 → `llama.cpp`） | 进程内 |

### 4.2 三层鉴权隔离

三类凭证按路径前缀严格隔离、互不复用：

- **`/v1/*`**：仅接受 API Key（`Authorization: Bearer` 或 Anthropic 的 `x-api-key`）。未创建过任何 key 时处于开发开放模式；**一旦创建过 key，即使删光也不会回到开放模式**（`api_keys.json` 的 `require_auth` 标记）。
- **Router `/control/*`**：仅接受配对令牌（`~/.bicycle/pairing.json` 中的 `token`）。
- **Agent `/control/*`**：仅接受独立 Agent token（`~/.bicycle/agent-token.json` 或桌面启动器运行时注入），与 Router pairing token / API Key 完全隔离。
- **KB 服务 `/control/kb/*` 与 `/v1/kb/query`**：仅接受独立 KB token（`~/.bicycle/kb-token.json` 或桌面启动器运行时注入），不复用 pairing token 或 Router API Key。
- **Agent → Router `/v1/*`**：桌面启动器生成 runtime-only API key 并仅在内存注入 Router（不写入 `api_keys.json`）与 Agent 配置；不使用配对令牌访问 `/v1`。
- **`/models/*` 与 `:8444` gRPC**：使用按设备签发的 `device_token`（首次扫码时使用短期 `pairing_secret` 或局域网发现 + 控制台审批换取）。

> **传输安全边界**：按自托管局域网定位，`:8443` HTTP API 面默认为明文 HTTP（可设置 `http_tls = true` 复用路由端自签证书，或置于反向代理 TLS 之后）；`:8444` Worker gRPC 链路强制启用基于 `rustls`（`ring`）的 TLS 与证书指纹固定。

---

## 5. 关键数据流

### 5.1 模型三段式流转

1. **互联网 / 镜像 → PC 仓库**：PC 端多源下载器（支持 `.part` 断点续传与国内镜像）只下载一次，校验 SHA-256 后原子落盘并索引（目录元数据位于 `catalog.json`）。
2. **PC 仓库 → 手机存储**：手机通过 `:8443` 的 HTTP Range 接口断点续传（进度经 gRPC 上报），落盘到 `/sdcard/Bicycle/models/<id>/`（无“所有文件访问”权限时回退应用外部目录），完成二次 SHA-256 校验，受配额与 LRU 策略约束。
3. **手机存储 → `:llm` 运行**：`worker-core` 驱动加载/切换/卸载状态机（支持 `drain` / `cancel` / `queue` 与失败回滚），`:llm` 进程通过 mmap 加载模型并常驻。

### 5.2 会话与推理编排

- **历史与数据归属**：Router 的 `~/.bicycle/sessions.db` 仅保存 `/v1/conversations` 与 `stored_responses`（无 Agent 表/列）；桌面 Agent 会话、消息、Agent 档案、工作区授权与工具 trace 位于独立 `~/.bicycle/agent.db`（`desktop/crates/agent/migrations/agent`）。两套数据库完全独立；旧版混有 Agent 表的 `sessions.db` 按破坏性变更在启动时直接重建，不做数据迁移。手机 KV 仍只是临时缓存。
- **编排入口**：推理放置与流式 pump 位于 `core/crates/router/src/inference/chat.rs`；桌面会话轮次编排/工具循环/上下文管理位于 `desktop/crates/agent/src/service.rs`，通过 `desktop/crates/agent/src/provider.rs` 以标准 HTTP `/v1` 调用 Router（不再直连 Router 内部 `Scheduler`/`worker_link`）。
- **分词与模板在 Worker**：tokenizer 与聊天模板存在于 GGUF 内，由 `core/crates/worker-llama`（`minijinja`）在 Worker 侧执行；Router 不引入 tokenizer 或模板引擎（`/apply-template` 返回 501）。

### 5.3 私有知识库（KB）数据流

- **入库**：文档经 KB 服务 `/control/kb/*` 提交 → `desktop/crates/kb` 分块 → `desktop/crates/kb`（`service` feature）通过 Router `/v1/embeddings` 生成向量 → 原子写入 `~/.bicycle/kb.db`。
- **检索与回答**：问题经 KB 服务 `/v1/kb/query` 或 `/control/kb/query` 发起 → 向量 + BM25 混合检索 top-k → 拼入带编号参考资料 → 通过 Router `/v1/chat/completions` 生成带引用 `[n]` 的回答。

### 5.4 配对、发现与自动重连

- **首次配对**：手机扫描 PC 控制台二维码（携带地址、证书指纹与 `pairing_secret`）或经局域网发现并在控制台审批 → 建立 TLS 连接并校验证书指纹 → 发送 `Hello` → PC 返回并保存该设备专属的 `device_token`。
- **后续上线**：mDNS / UDP 发现新地址 → 指纹校验通过 → `Hello(device_token)` 自动注册上线；断线后指数退避重连，网络切换或地址变化立即重试。

---

## 6. 延伸文档索引

- 开发者与 Agent 协作规范：[AGENTS.md](AGENTS.md)
- 快速开始与配置示例：[README.md](README.md)
- 开发环境搭建（Node 22 + pnpm / Rust / Android）：[docs/development.md](docs/development.md)
- HTTP API 与三层鉴权明细：[docs/http-api.md](docs/http-api.md)
- Worker ↔ Router gRPC 协议：[docs/worker-protocol.md](docs/worker-protocol.md)
- 会话历史与编排设计：[docs/chat-sessions.md](docs/chat-sessions.md)
- 私有知识库助手：[docs/kb-assistant.md](docs/kb-assistant.md)
- 独立 LLM/Agent 核心：[docs/llm-agent.md](docs/llm-agent.md)
- Android App 页面与状态流：[docs/android-app.md](docs/android-app.md)
- `llama.cpp` 集成与构建说明：[docs/llama-cpp.md](docs/llama-cpp.md)
- 模型生命周期、同步与温控策略：[docs/model-lifecycle.md](docs/model-lifecycle.md)
- 硬件估算、V1–V3 路线图与已决设计：[docs/roadmap.md](docs/roadmap.md)
