# Router 与 PC 客户端（Agent / LLM）拆分设计

> 版本：v0.1
> 日期：2026-12-28
> 范围：将 `bicycle-router` 中的 LLM / Agent / 会话应用职责拆出，恢复 Router 为纯粹的推理路由与模型中转控制面
> 关联文档：[ARCHITECTURE.md](../ARCHITECTURE.md)、[llm-agent.md](llm-agent.md)、[chat-sessions.md](chat-sessions.md)、[http-api.md](http-api.md)

---

## 1. 背景与目标

### 1.1 现状问题

当前 `bicycle-router` 同时承担了「推理网关」和「PC 客户端 Agent 应用」两类职责：

1. **编译期耦合**
   - `core/crates/router/Cargo.toml` 默认开启 `builtin-agent`，直接依赖 `bicycle-llm`。
   - 默认同时开启 `local-embeddings`，把 `worker-core` / `worker-llama` / `llama.cpp` 编入 Router。
   - Router 还依赖 `bicycle-kb`，承载知识库问答与本地嵌入编排。
   - 无头部署只能用 `--no-default-features` 裁剪，功能形态被 Cargo feature 分裂成两套。

2. **运行期耦合**
   - `conversations/service.rs` 在 Router 进程内跑 Agent loop、工具调用、workspace 沙箱、上下文压缩和会话单飞锁。
   - `conversations/agent_provider.rs` 的 `WorkerChatProvider` 绕过 HTTP，直接调用 Router 内部的 `chat::dispatch_chat_with_sampling` / `Scheduler` / `worker_link`。
   - `api/control/sessions.rs` 的 `/control/sessions/{id}/messages`、`/control/sessions/{id}/stop` 会启动并驱动 Agent。
   - `api/control/agents.rs` 直接操作 `bicycle_llm::agent::store::AgentStore`。
   - `api/control/workspace.rs` 的文件浏览/工作区授权接口属于 Agent 工具沙箱的一部分。

3. **启动与生命周期耦合**
   - `desktop/src-tauri/src/main.rs` 只启动 `bicycle_router::server::run(config)`。
   - Agent 没有独立服务入口、端口、健康检查、访问令牌和启停生命周期，只是 Router 进程内的一个 feature。

4. **数据耦合**
   - `sessions.db` 同时存放 Router `/v1` API 会话/亲和历史和桌面 Agent 会话、Agent 档案、工作区目录、工具审计记录。
   - Agent 相关配置（`AgentConfig`、SLM 级联配置等）混在 Router config 中。

### 1.2 目标

- **Router 保持独立、轻量、可无头部署**：只负责 Worker 路由、调度、模型仓库、同步、鉴权和 `/v1` 模型中转。
- **Agent / LLM 归属 PC 客户端**：Agent loop、Provider 客户端、工具/工作区/MCP、Agent 会话和档案由 PC 客户端侧服务承载。
- **PC 启动时启动 Agent 服务**：Agent 在 PC 客户端启动阶段拉起，不再依附 Router 进程。
- **Agent 只通过标准 HTTP `/v1` 调用 Router**：不再引用 Router 内部状态、调度器或 worker link。
- **数据、配置、API、依赖彻底按所有权拆分**：Router 不依赖 `bicycle-llm`，不默认依赖 `bicycle-kb` / `llama.cpp`。

### 1.3 非目标

- 本轮不改动 Worker 协议（`worker.proto` 的模型推理/同步/状态帧保持兼容）。
- 本轮不改变手机端 Android Worker 的职责和模型执行链路。
- 本轮不重构 `/v1` 模型 API 的协议形状（仅补充内部关联/亲和所需的可选头）。
- 本轮不实现 Agent 跨设备迁移或云端 Agent 服务。

---

## 2. 当前耦合点盘点

| 耦合点 | 位置 | 目标归属 |
|---|---|---|
| `builtin-agent` feature / `bicycle-llm` 依赖 | `core/crates/router/Cargo.toml` | 删除，迁入 `bicycle-agent` |
| `WorkerChatProvider` 直连调度器 | `core/crates/router/src/conversations/agent_provider.rs` | 删除，改用 HTTP Provider |
| Agent turn 编排 / 工具循环 / ContextManager | `core/crates/router/src/conversations/service.rs` | 迁入 `bicycle-agent` |
| Agent 档案 CRUD | `core/crates/router/src/api/control/agents.rs` | 迁入 `bicycle-agent` |
| `/control/sessions*` 对话接口 | `core/crates/router/src/api/control/sessions.rs` | 迁入 `bicycle-agent` |
| 工作区文件接口 | `core/crates/router/src/api/control/workspace.rs` | 迁入 `bicycle-agent` |
| `AppState::conversation_context()` / `agents()` | `core/crates/router/src/state.rs` | 删除 |
| Agent 错误映射 | `core/crates/router/src/api/errors.rs` | 迁入 `bicycle-agent` |
| `AgentConfig` / SLM 级联配置 | `core/crates/router/src/config.rs` | 拆到 `bicycle-agent` 配置 |
| `sessions.db` 中的 Agent 表 | `core/crates/router/migrations/app` | 新 `agent.db`，旧库只做兼容/迁移 |
| PC 仅启动 Router | `desktop/src-tauri/src/main.rs` | PC 启动器启动 Router + Agent |
| KB / 本地嵌入 | `core/crates/router/src/api/{v1,control}/kb.rs`、`inference/{kb,embeddings}.rs`、`local_worker.rs` | 后续拆出为独立 PC 服务/可选 Worker |

---

## 3. 目标架构

### 3.1 逻辑拓扑

```text
┌──────────────────────────── PC 客户端进程 / 桌面端 ────────────────────────────┐
│                                                                              │
│  desktop (Tauri + React)                                                │
│      │  router_access (endpoint + pairing token)                             │
│      │  agent_access  (endpoint + agent token)                               │
│      ▼                                                                       │
│  ┌──────────────────────┐        HTTP /v1         ┌───────────────────────┐  │
│  │  bicycle-agent       │  ───────────────────►   │  bicycle-router       │  │
│  │  (PC 客户端服务)      │   loopback + API Key     │  (独立推理网关)        │  │
│  │                      │                          │                       │  │
│  │ - Agent loop         │                          │ - Worker gRPC :8444   │  │
│  │ - Tools / Workspace  │                          │ - /v1 API :8443       │  │
│  │ - MCP / Profiles     │                          │ - Scheduler           │  │
│  │ - agent.db           │                          │ - Model repo / sync   │  │
│  │ - /control/agents*   │                          │ - Pairing / API keys  │  │
│  │ - /control/sessions* │                          │ - /control/{devices,  │  │
│  │ - /control/workspace*│                          │   workers, models...} │  │
│  └──────────────────────┘                          └───────────┬───────────┘  │
└───────────────────────────────────────────────────────────────┼──────────────┘
                                                                │ gRPC + TLS
                                                                ▼
                                                     Android Worker / PC Worker
```

### 3.2 依赖方向约束

```text
desktop
  ├── bicycle-router       （不依赖 bicycle-llm / Agent / KB）
  └── bicycle-agent        （依赖 bicycle-llm）
          │
          └── HTTP /v1 ──► bicycle-router
```

硬性约束：

1. `bicycle-router` 不得依赖 `bicycle-llm`、`bicycle-agent`、`bicycle-kb`。
2. `bicycle-llm` / `bicycle-agent` 不得依赖 `bicycle-router` 的内部模块（`AppState`、`Scheduler`、`worker_link`、`chat::dispatch_chat`）。
3. Agent 调用模型只能通过 HTTP `/v1/chat/completions` 或 `/v1/messages`（以及后续 `/v1/responses`）完成。
4. Router 的 `/v1` 响应/流式格式保持 OpenAI / Anthropic 标准；内部扩展只通过可忽略的可选 HTTP 头表达。

---

## 4. 模块归属

### 4.1 留在 `core/crates/router`（`bicycle-router`）

- Worker 链路：gRPC/TLS、Hello/鉴权、配对、mDNS/UDP 发现、设备注册
- 模型仓库：catalog/manifest、下载、同步、HTTP Range 文件服务
- 调度与推理：Scheduler、模型加载/切换/卸载、生成流、取消、Embedding 中转
- 对外 API：
  - `/v1/chat/completions`
  - `/v1/completions`
  - `/v1/embeddings`
  - `/v1/messages`、`/v1/messages/count_tokens`
  - `/v1/responses*`
  - `/v1/models*`
  - `/v1/conversations*`
- 控制面：
  - `/control/overview`
  - `/control/devices*`
  - `/control/workers*`
  - `/control/downloads*`
  - `/control/models*`
  - `/control/pairing*`
  - `/control/api-keys*`
  - `/control/logs`（仅 Router 自身日志）
- 本地数据：
  - Router 自身的 `sessions.db`（仅 `/v1` 会话亲和和 `/v1/conversations`）

### 4.2 新建 `desktop/crates/agent`（`bicycle-agent`）

目录建议：

```text
desktop/crates/agent/
  Cargo.toml
  migrations/agent/        # agent.db 迁移
  src/lib.rs
  src/main.rs              # 独立 PC 客户端 Agent 服务入口
  src/config.rs            # AgentConfig
  src/store.rs             # agent.db: sessions/messages/agents/workspace_roots/tool_trace
  src/service.rs           # Agent turn 编排、single-flight、上下文缓存
  src/provider.rs          # 基于 bicycle_llm::HttpProvider 的 Router /v1 客户端
  src/api/
    mod.rs
    auth.rs                # Agent token 鉴权
    sessions.rs            # /control/sessions*（SSE）
    agents.rs              # /control/agents*
    workspace.rs           # /control/workspace*
```

职责：

- 运行 `bicycle_llm::Agent` 循环、上下文压缩、工具调用、验证/升级
- 将 Agent 模型调用改为指向本机 Router `/v1` 的 HTTP Provider
- 保留现有桌面端 SSE 事件格式，减少前端改动
- 持有 `agent.db` 与独立 `AgentConfig`
- 只监听回环地址（默认 `127.0.0.1`）

### 4.3 `desktop/crates/llm`（`bicycle-llm`）

- 保持纯核心库 + CLI/TUI 定位：
  - Provider 客户端（OpenAI / Anthropic）
  - Agent loop、context、MCP、workspace
  - 独立 CLI/TUI
- 将当前供 Router 使用的 `store` feature（AgentStore）迁移到 `bicycle-agent`，由 Agent 服务统一管理数据库与 HTTP API；如短期保留可标记 deprecated，后续移除。

---

## 5. PC 启动与生命周期

### 5.1 桌面端启动流程

`desktop/src-tauri/src/main.rs`（或新的 PC 启动器模块）启动时：

1. 加载 `RouterConfig`，启动 `bicycle-router` 服务。
2. 等待/获取 Router 实际监听地址（支持 `port = 0` 动态端口）。
3. 加载 `AgentConfig`，注入 Router base URL 和 loopback API Key，启动 `bicycle-agent` 服务。
4. 向 WebView 暴露 IPC：
   - `router_access`: `{ endpoint, token }`（原有）
   - `agent_access`: `{ endpoint, token }`（新增）
5. 任一服务失败时记录日志并保持可诊断状态；关闭应用时有序停止两个服务。

### 5.2 Headless / 独立运行

- `bicycle-router` 二进制：仅启动 Router，不包含也不自动启动 Agent；继续支持 headless/Sidecar 部署。
- `bicycle-agent` 二进制：独立启动 PC 客户端 Agent 服务，通过配置连接已有 Router。
- 可选新增 `bicycle-pc` supervisor 一键拉起 Router + Agent（桌面端之外的可选入口）。

### 5.3 前端 API 拆分

`desktop/src/api.ts` 按服务拆分：

| 功能 | 目标服务 |
|---|---|
| 概览、设备、Worker、模型仓库、下载、配对、API Key、Router 日志 | Router `/control/*` |
| 对话会话、消息流、Agent 档案、工作区文件、工具 trace | Agent `/control/*` |
| 模型调用（内部） | Agent → Router `/v1/*` |

浏览器开发回退：

- 现有 `bicycle.endpoint` / `bicycle.token` 保留给 Router
- 新增 `bicycle.agentEndpoint` / `bicycle.agentToken` 给 Agent

### 5.4 配置拆分

Router 保留：

```toml
[api]
# ...
[worker]
# ...
[routing]
enabled = true
classifier_model = "..."
classifier_max_tokens = 8
classifier_timeout_secs = 300
default_model = "..."
[[routing.rules]]
intent = "..."
model = "..."
device = "..."
```

Agent 新增独立配置（建议文件 `agent.toml` 或 `config.toml` 中 `[agent]` 独立解析，由 `bicycle-agent` 拥有）：

```toml
[agent]
bind = "127.0.0.1"
port = 0                  # 0 = 启动时动态分配
router_url = "http://127.0.0.1:8443"
router_api_key = "sk-..." # 也可由 PC 启动器 runtime 注入

[agent.workspace]
roots = []

[agent.retry]
max_retries = 3
base_delay_ms = 1000
max_delay_ms = 8000
```

SLM 级联（`slm_model` / `escalation_model`）属于 Agent 编排能力，迁入 Agent 配置。

---

## 6. Agent → Router HTTP 契约

### 6.1 认证

- Agent 作为本地 `/v1` 客户端，使用 Router API Key 鉴权：
  - `Authorization: Bearer <router_api_key>`，或 `x-api-key`。
- PC 启动器为 Agent 注入 runtime-only key（或从 Router 配置读取），不把 pairing token 复用到 `/v1`。
- Router 保持 `/v1` 与 `/control` 凭证隔离，不因 Agent 拆分而改变三层鉴权边界。

### 6.2 调度亲和（不污染 `/v1` 会话语义）

Agent 发起多轮请求时每次发送完整消息历史（无状态）。为了避免请求在不同 Worker 间漂移导致 KV 无法复用，Router 支持内部可选请求头：

```http
x-bicycle-affinity: <agent_session_id>
```

语义：

- 仅让 Scheduler 按该 key 绑定 Worker 亲和；
- 不创建/写入 Router `sessions.db` 会话记录；
- 不触发 `/v1` 历史回放逻辑；
- 未传该头时保持现有标准 `/v1` 行为完全不变。

### 6.3 全链路追踪

- Agent 每次模型调用携带：
  ```http
  x-request-id: <turn_trace_id>
  ```
- 复用现有 trace 链路：Agent 日志 → Router HTTP middleware → `RouterMessage.trace_id` → Worker gRPC/Android `:llm` 日志。
- 若 Agent 收到前端请求带 `x-request-id`，优先沿用该值。

### 6.4 响应元数据

桌面聊天当前展示的 `device_id` / `prompt_tokens` 等 placement 信息：

- 可选方案：Router 在流式/非流式 `/v1` 响应头返回内部元数据：
  ```http
  x-bicycle-device-id: phone-1
  x-bicycle-model-id: qwen2.5-7b-instruct-q4_k_m
  x-bicycle-request-id: <worker request_id>
  ```
- Agent HTTP Provider 读取响应头并映射到原有 SSE `started` / `finished` 事件字段。
- 第一阶段若暂不实现，Agent UI 可先省略 placement 字段，不影响协议正确性。

### 6.5 取消与超时

- 前端停止 → Agent 关闭到 Router `/v1` 的 HTTP/SSE 连接 → Router 检测客户端断连并发送 Worker `Stop`。
- Agent Provider 超时需与 Router 慢速模型预算对齐（已有默认 3600s，可配置化）。
- 需要新增端到端测试：Agent HTTP 客户端断连后 Router 生成确实被取消。

---

## 7. 数据拆分与迁移

### 7.1 数据库归属

| 数据库 | 归属 | 内容 |
|---|---|---|
| `~/.bicycle/sessions.db` | Router | `/v1/conversations`、`/v1` 亲和会话与消息、Router 侧内部记录 |
| `~/.bicycle/agent.db` | Agent | 桌面聊天会话、消息、Agent 档案、workspace roots、工具 trace |

### 7.2 迁移策略（破坏性清理，不保留旧数据）

1. `bicycle-agent` 直接创建并拥有独立的 `agent.db`，不再读取或导入 Router 旧 `sessions.db`。
2. `bicycle-router` 拥有干净的 `sessions.db`（仅 `sessions` / `messages` / `stored_responses`）；启动时若检测到拆分前的旧 schema（`agents` / `workspace_roots` / `tool_audit` 表或 `agent_id` / `tool_trace` 列），直接删除旧库文件并重建。
3. 旧桌面会话、Agent 档案、工作区配置与工具审计数据不迁移、不保留。
4. 新安装直接创建各自数据库，无旧数据导入步骤。

### 7.3 Router 迁移策略

- Router 迁移不再包含任何 Agent 表或列。
- 该清理为破坏性 schema 变更，旧 `sessions.db` 会在启动时被重建。

---

## 8. 安全与观测

### 8.1 安全

- Agent 服务仅绑定 `127.0.0.1`，不暴露到局域网。
- Agent 自身 HTTP 接口使用独立 `agent token`（由 Tauri IPC 注入前端），不复用 Router API Key 或 pairing token。
- Agent 调用 Router `/v1` 使用 Router API Key；禁止使用 `.bicycle/pairing.json` 中的 pairing token 访问 `/v1`。
- 工作区沙箱、符号链接/路径穿越校验随 Agent 服务迁移，保留现有安全约束。
- `/control/agents`、`/control/sessions`、`/control/workspace` 的鉴权从 Router pairing token 改为 Agent token，避免跨服务凭证混用。

### 8.2 可观测性

- Router 日志：请求 trace、Worker dispatch、排队、超时、Worker 错误。
- Agent 日志：turn 生命周期、工具调用、重试/升级、Provider HTTP 错误。
- 同一 `x-request-id` 串联：
  - Agent 日志
  - Router HTTP / Scheduler 日志
  - gRPC Worker 帧（`trace_id`）
  - Android `:llm` 日志
- `/healthz`：
  - Router 保持自身健康与版本信息
  - Agent 提供独立 `/healthz`（PC 启动器各自探活）

---

## 9. 分阶段实施计划

### Phase 1：建立边界与 Agent HTTP Provider

- [x] 新建 `desktop/crates/agent` 骨架（lib + bin），定义 `AgentConfig` 与 Agent 入口。
- [x] `bicycle-llm` 增加/验证 HTTP Provider 对接本机 Router `/v1` 的能力：
  - SSE 流式、usage、工具信封文本流
  - 取消（断开 HTTP 连接）
  - `x-request-id` 透传
- [x] Router `/v1` 增加内部可选头：
  - `x-bicycle-affinity`（只调度亲和、不落库）
  - placement 响应头（可选）
- [x] 迁移 `conversations/service.rs`、`conversations/agent_provider.rs` 到 `bicycle-agent`，删除 `WorkerChatProvider` 内部直连实现。
- [x] Router 移除 `builtin-agent` feature、`bicycle-llm` 依赖、Agent 相关模块与错误类型。

### Phase 2：API、启动与前端拆分

- [x] `/control/sessions*`、`/control/agents*`、`/control/workspace*` 由 `bicycle-agent` 提供。
- [x] Tauri 启动时同时启动 Router + Agent 服务，新增 `agent_access` IPC。
- [x] 前端 `api.ts` 拆分 Router / Agent endpoint 与 token；浏览器开发回退补齐。
- [x] 更新 `ARCHITECTURE.md`、`AGENTS.md` 的启动与目录说明。

### Phase 3：数据迁移与回归

- [x] `agent.db` migration；旧 `sessions.db` 按破坏性变更直接丢弃重建（不导入旧数据）。
- [x] 测试拆分：
  - Router 无 `builtin-agent` feature 可编译、运行全部 Router 测试
  - Agent 使用 mock Router HTTP Server 测试流式、工具、取消、重试
  - 联调：Agent → Router → Worker（mock engine）端到端 SSE / trace / cancel
- [x] 验证桌面端完整链路：启动、打开历史会话、流式回复、工具执行、停止生成、重启恢复。

### Phase 4：Router 进一步去耦合（KB / 本地推理）

- [x] 将 `bicycle-kb`、`/v1/kb/query`、`/control/kb/*` 移出 Router 默认构建，独立为 PC 客户端知识库服务。
- [x] 将 `local-embeddings` / `local-worker`（`worker-core` + `worker-llama`）从 Router 默认依赖和进程内任务中移出：
  - 作为独立 PC Local Worker 进程运行
  - 经回环 gRPC 连接 Router，与手机 Worker 同一协议
- [x] Router 依赖收敛为：`bicycle-protocol` + axum / tonic / sqlx / reqwest / TLS / 发现等纯路由与中转能力。

---

## 10. 验收标准

1. `bicycle-router` 的 `Cargo.toml` 不再包含 `bicycle-llm`、`bicycle-kb`，默认构建不编译 `llama.cpp`。
2. `cargo check -p bicycle-router` 不需要 `builtin-agent` / `local-embeddings` feature 即可通过。
3. `grep` Router 源码无 `bicycle_llm::`、`WorkerChatProvider`、`agents`/`sessions/{id}/messages` 等 Agent 业务代码。
4. 单独启动 `bicycle-router` 时：`/v1` 中转、Worker 调度、模型管理可用；不监听 Agent 端口、不启动 Agent 任务。
5. PC 启动（桌面端）时：Router 与 Agent 两个服务均启动并健康，前端可正常打开历史会话并流式对话。
6. Agent 通过 `/v1` 调用的请求日志、Router 调度日志、gRPC 帧、Android `:llm` 日志共享同一个 `x-request-id`。
7. 用户点击停止时，Agent 断开 HTTP SSE 后 Router 会向 Worker 下发 Stop，生成可中断。
8. 旧 `sessions.db` 中桌面会话/Agent 档案/工作区配置不再保留；Router 检测到旧 schema 时重建干净数据库。
9. 现有 `/v1` OpenAI/Anthropic SDK 兼容测试、Worker 协议测试、Android 端流程不回归。

---

## 11. 风险与缓解

| 风险 | 缓解 |
|---|---|
| Agent 改用 HTTP `/v1` 后失去 KV 调度亲和 | Router 支持内部 `x-bicycle-affinity` 头；不占用标准 `prompt_cache_key` 持久语义 |
| SSE 断连取消语义回退 | 增加 Agent → Router → Worker 取消端到端测试；Router 流式处理器检测发送失败并 Drop Generation |
| 桌面聊天会话数据丢失 | 本次按破坏性变更明确不保留旧数据；如需保留，用户需在升级前自行备份 `sessions.db` / `agent.db` |
| Agent 服务端口冲突 / 启动失败 | 默认 `port = 0` 动态端口 + IPC 传递；健康检查与清晰错误日志 |
| 双服务凭证混用 | Agent token 与 Router pairing token / API Key 完全分离；仅回环监听 |
| 本地嵌入 / KB 依赖仍拖慢 Router | 放到 Phase 4 独立进程/可选服务；先保证 LLM/Agent 拆分落地 |
| 桌面壳变厚违反极薄原则 | Tauri `main.rs` 仅做服务启动编排与 IPC 暴露，业务逻辑仍在 `bicycle-agent` / `bicycle-router` crate 内 |
