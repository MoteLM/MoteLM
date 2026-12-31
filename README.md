# Bicycle

**把手机变成大模型推理节点，由 PC 统一管理和调度，对外提供 OpenAI / Anthropic 兼容的推理服务。**

Bicycle 是一个局域网内自托管的推理系统：

- **PC 路由端（Router）**：Rust（axum / tonic）+ Tauri + React，负责模型仓库、设备发现、配对、调度、HTTP 中转与会话历史。PC 没有显卡也能用。
- **PC 客户端服务**：独立的 `bicycle-agent`（桌面会话、Agent 档案、工作区沙箱与工具循环）、`bicycle-kb-service`（私有知识库入库、混合检索与带引用回答）和 `bicycle-local-worker`（可选的 PC 本机推理/嵌入 Worker），均通过标准 HTTP `/v1` 或回环 gRPC 连接 Router，不依赖 Router 内部模块。
- **手机端（Android Worker）**：Kotlin/Compose 界面 + Rust 核心 + llama.cpp，负责下载/存储模型、加载运行、后台常驻推理。
- **协议**：手机与 PC 之间走 gRPC（TLS），PC 对应用暴露 OpenAI / Anthropic 兼容的 HTTP API。

![PC 控制台概览](docs/images/pc-console/overview.png)

---

## 目录

- [功能特性](#功能特性)
- [界面预览](#界面预览)
- [架构总览](#架构总览)
- [快速开始](#快速开始)
- [配置](#配置)
- [使用示例](#使用示例)
- [目录结构](#目录结构)
- [文档](#文档)
- [常见问题](#常见问题)
- [许可](#许可)

## 功能特性

- **手机即推理节点**：GGUF 模型在手机上通过 llama.cpp 运行（CPU / Vulkan），PC 只做控制面与路由。
- **PC 本机 Worker（独立进程）**：`bicycle-local-worker` 复用 `worker-core` + `worker-llama`，经回环 gRPC 走与手机完全相同的 Worker 协议；默认 `embedding_only = true` 仅上报嵌入模型，`--all-models` 可作完整本机聊天 Worker。Router 默认构建不编译 `llama.cpp`。
- **模型只在 PC 下载一次**：PC 维护模型仓库，手机通过局域网同步（断点续传 + sha256 校验）。
- **扫码配对 + 自动重连**：二维码一次性配对，之后 mDNS 自动发现、TLS 指纹校验、断线指数退避重连；mDNS 被屏蔽时可用缓存地址或 UDP 广播兜底。
- **OpenAI / Anthropic 兼容接口**：`/v1/models`、`/v1/chat/completions`、`/v1/completions`、`/v1/responses`、`/v1/embeddings`、`/v1/conversations` 全套会话 API，以及 `/v1/messages`（Anthropic Messages，SSE 流式）和 `/v1/messages/count_tokens`，可直接接入 OpenAI SDK、Anthropic SDK（含 Claude Code）、脚本和 Agent。
- **工具调用与 JSON 约束输出**：`/v1/chat/completions` 支持 OpenAI `tools` / `tool_choice`，以及 `response_format`（JSON 对象 / JSON Schema）；worker 端用 GBNF 语法约束小模型输出，工具历史自动回放。
- **私有知识库与 Agent**：独立 `bicycle-kb-service` 提供文档分块、SQLite 向量/BM25 混合检索和带引用 `[n]` 的 RAG 回答；`bicycle-agent` 提供桌面会话、Agent 档案、工作区沙箱、工具/MCP 循环与独立 `agent.db`。
- **小模型路由与外部上游**：请求 `model: "auto"` 时可按分类模型/关键词规则路由到不同模型与设备；`[[upstreams]]` 可将本地不提供的模型转发到 OpenAI / Anthropic 兼容上游，并支持跨协议转换与本地无节点时自动回退。
- **多层鉴权与进程隔离**：`/v1` 用 API key，Router `/control` 用配对令牌，Agent / KB 各自使用独立 token，手机端用设备 token，互不复用；手机 `:llm` 推理进程与主进程隔离。
- **桌面控制台**：设备管理、模型仓库、对话、知识库、日志、API 密钥一屏管理。

## 界面预览

### PC 控制台（真实截图）

| 概览 | 设备（配对二维码与设备列表） |
|---|---|
| ![概览](docs/images/pc-console/overview.png) | ![设备](docs/images/pc-console/devices.png) |
| **对话** | **日志** |
| ![对话](docs/images/pc-console/chat.png) | ![日志](docs/images/pc-console/logs.png) |
| **模型仓库** | **API 密钥** |
| ![模型仓库](docs/images/pc-console/models.png) | ![API 密钥](docs/images/pc-console/api-keys.png) |
| **API 接入** | **命令面板（Ctrl+K）** |
| ![API 接入](docs/images/pc-console/api-access.png) | ![命令面板](docs/images/pc-console/command-palette.png) |

### Android App（真机截图）

> Redmi 22041211AC · Android 14。

| 概览 | 配对与连接 |
|---|---|
| ![概览](docs/images/android/home.png) | ![配对与连接](docs/images/android/connect.png) |
| **模型** | **日志** |
| ![模型](docs/images/android/models.png) | ![日志](docs/images/android/logs.png) |
| **设置** | |
| ![设置](docs/images/android/settings.png) | |

## 架构总览

```
┌──────────────────────────── PC 客户端（Tauri + React） ────────────────────────────┐
│  控制台 UI（React）                                                                 │
│      │ router_access              │ agent_access              │ kb_access           │
│      ▼                            ▼                           ▼                    │
│  ┌──────────────────────┐   ┌──────────────────────┐   ┌──────────────────────┐   │
│  │ bicycle-router       │◄──│ bicycle-agent        │   │ bicycle-kb-service   │   │
│  │ 控制面 & 推理路由     │   │ 会话 / 档案 / 工作区  │   │ 文档入库 / 检索 / RAG │   │
│  │  • /v1 模型 API      │   │ 工具循环 / MCP        │   │  • kb.db             │   │
│  │  • /control 控制面   │   │  • agent.db          │   │  • 独立 KB token     │   │
│  │  • 设备注册表/调度器 │   └──────────┬───────────┘   └──────────┬───────────┘   │
│  │  • 模型仓库 / 文件服务│              │ HTTP /v1（标准 OpenAI 接口）             │
│  │  • sessions.db      │◄─────────────┴──────────────────────────┘               │
│  │  • mDNS / UDP 发现  │                                                          │
│  └───────┬─────────────┘                                                          │
└──────────┼────────────────────────────────────────────────────────────────────────┘
           │ 回环 gRPC :8444                         │ 局域网 TLS + gRPC (:8444)
           ▼                                         ▼
┌──────────────────────┐                 ┌──────────────────────────────────────────┐
│ bicycle-local-worker │                 │              Android 手机端               │
│ 可选 PC 本机 Worker   │                 │  App 进程（Compose UI + 前台服务）        │
│ 默认仅嵌入模型        │                 │  └─ worker-core：发现/同步/存储/状态机    │
│ 复用 worker-core +   │                 │           │ AIDL/Binder                   │
│ worker-llama         │                 │           ▼                               │
└──────────────────────┘                 │      :llm 进程 ── llama.cpp（CPU/Vulkan） │
                                         └──────────────────────────────────────────┘
```

设计原则：控制面与数据面分离、协议先行、把手机当不可靠节点、推理进程隔离。Router 只依赖 `bicycle-protocol` 与路由/中转依赖，不依赖 `bicycle-llm` / `bicycle-agent` / `bicycle-kb` / `worker-llama`；Agent 与 KB 只通过标准 HTTP `/v1` 调用 Router。完整架构见 [ARCHITECTURE.md](ARCHITECTURE.md)。

端口约定：

| 端口 | 用途 |
|---|---|
| `8443` | Router HTTP API（`/v1`、`/control`、`/healthz`、模型文件下载） |
| `8444` | Worker gRPC 链路（手机与 PC Local Worker 连接，TLS） |
| `37020` | UDP 发现兜底 |
| 动态回环端口 | `bicycle-agent` 与 `bicycle-kb-service`（`port = 0` 时启动分配，由桌面启动器通过 IPC 获取） |

## 快速开始

### 环境要求

| 组件 | 要求 |
|---|---|
| PC | Windows / Linux / macOS，Rust 1.94.1+（Edition 2024）；首次编译 `llama-sys` 需要 CMake、C/C++ 工具链与 libclang |
| 前端 | Node.js 22 LTS（≥ 22.12，推荐 nvm 管理）+ `pnpm` 10.x |
| Android | JDK 17+、Android SDK 36、NDK `28.2.13676358`（交叉编译 Rust 时需要） |

### 1. 运行 PC 路由端

```powershell
# 编译并启动 router（首次运行会在 ~/.bicycle 生成默认配置）
cd core
cargo run -p bicycle-router
```

启动后：

- HTTP API：`http://127.0.0.1:8443`
- 配置目录：`%USERPROFILE%\.bicycle`（Windows）或 `~/.bicycle`，可用 `BICYCLE_HOME` 覆盖
- 配对身份与令牌：`~/.bicycle/pairing.json`
- 可选独立服务：
  - `cd desktop && cargo run -p bicycle-agent`（读取 `~/.bicycle/agent.toml`，独立 token `agent-token.json`）
  - `cd desktop && cargo run -p bicycle-kb --features service --bin bicycle-kb-service`（读取 `~/.bicycle/kb.toml`，独立 token `kb-token.json`）
  - `cd core && cargo run -p bicycle-local-worker`（读取 `~/.bicycle/local-worker.toml`，默认仅嵌入模型；`--all-models` 作为完整本机 Worker）

### 无界面部署（仅路由端）

不需要 Tauri 控制台时，`bicycle-router` 本身就是完整的控制面，适合部署在常开的 PC、小主机或服务器上：

```powershell
bicycle-router.exe                          # 读取默认配置 ~/.bicycle/config.toml
bicycle-router.exe D:\bicycle\config.toml    # 或指定配置文件
bicycle-router --bind 127.0.0.1:0 --data-dir /path/to/data   # headless / 桌面 Sidecar 随机端口与隔离数据目录
bicycle-router --version                    # 查看版本与 Git 提交
bicycle-router --help
```

- 独立启动的 `bicycle-router` 在 HTTP 监听器绑定完成后，会向 `stdout` 输出**单行**就绪 JSON 并立即 flush，例如：
  `{"event":"ready","host":"127.0.0.1","port":54321,"version":"0.1.0","protocol_version":2}`（使用 `--bind 127.0.0.1:0` 时返回操作系统分配的实际端口，并同步用于配对二维码、mDNS 与模型拉取 URL）
- 控制台日志统一输出到 `stderr`（`[log].file` 滚动文件日志行为保持不变），避免日志污染 `stdout`
- headless / 桌面 Sidecar 集成可通过 `--control-token <token>`、`--control-token-stdin`（从 `stdin` 读取单行，避免命令行暴露明文）或环境变量 `BICYCLE_CONTROL_TOKEN` 传入会话级控制令牌（显式 CLI 参数优先级高于环境变量，`--control-token` 与 `--control-token-stdin` 互斥，拒绝空/全空白值）。设置后 `/control/*` **仅**接受该令牌，不再接受 `pairing.json` 中的配对令牌，且不会落盘或写入日志 / `stdout` 就绪 JSON；未设置时保持原有 `pairing.json` 默认行为。不影响 `/v1/*` API Key 与 gRPC 设备令牌鉴权。
- 宿主进程跟随退出：支持 `--exit-on-stdin-eof`（`stdin` 关闭达到 EOF 时触发优雅退出）与 `--parent-pid <pid>`（后台轮询指定父进程存活状态，父进程退出或不存在时触发优雅退出；`pid` 须大于 0），并统一响应 `SIGINT` / `SIGTERM` 以退出码 `0` 干净退出。同时使用 `--control-token-stdin` 与 `--exit-on-stdin-eof` 时，会先读取首行控制令牌再继续监听同一 `stdin` 直至 EOF；推荐宿主写入令牌后保持 `stdin` 打开，直到需要关闭时再关闭。

- 数据目录 `~/.bicycle`（可用 `BICYCLE_HOME` 覆盖）：配置、配对身份、模型仓库、日志与会话数据库都在这里；无头模式下 `/v1/conversations` 使用 `sessions.db`
- `bind = "0.0.0.0"` 时手机才能从局域网连入；端口 `8443`（HTTP API）、`8444`（worker gRPC）
- 无界面时用 curl 或任意 OpenAI 客户端访问 `/v1`；配对二维码由 `GET /control/pairing` 返回：

```bash
curl http://127.0.0.1:8443/control/pairing \
  -H "Authorization: Bearer <pairing.json 中的 token>"
```

- 手机也可以不扫码：手动填写路由端地址与 `pairing.json` 中的配对令牌即可
- 开机自启：Windows 可用任务计划程序或 NSSM 注册为服务；Linux/macOS 从源码 `cd core && cargo build -p bicycle-router --release` 后用 systemd/launchd

### 2. 运行 PC 控制台

依赖与脚本以 `pnpm` 为准（`pnpm-lock.yaml` 与 `tauri.conf.json`），不要混用 `npm`。

```powershell
cd desktop
pnpm install
pnpm tauri dev        # Tauri 窗口 + Vite HMR，自动拉起 Router / Agent / KB 服务与 Local Worker
```

Tauri 启动器会在同一进程内启动 Router、Agent 与 KB 服务，并 spawn 独立 `bicycle-local-worker` 子进程（需提前在 `core/` 与 `desktop/` 分别 `cargo build --workspace`，或准备好二进制）。启动器优先在桌面可执行文件同目录查找该 Worker；仅 debug 开发构建会在确认当前目录属于本仓库后，回退到 `core/target/{debug,release}/`。只调前端时用 `pnpm dev` 打开 `http://localhost:1420`，并在浏览器 localStorage 中设置：

- `bicycle.endpoint`：Router 地址，默认 `http://127.0.0.1:8443`
- `bicycle.token`：`pairing.json` 里的 `token`
- `bicycle.agentEndpoint` / `bicycle.agentToken`：Agent 地址与 `agent-token.json` 中的 token（默认 `http://127.0.0.1:8445`）
- `bicycle.kbEndpoint` / `bicycle.kbToken`：KB 服务地址与 `kb-token.json` 中的 token（默认 `http://127.0.0.1:8446`）

### 3. 构建 Android App

```powershell
# 只编译 Kotlin/Compose（不构建 Rust .so，UI 迭代最快）
gradlew.bat -p android :app:assembleDebug -PskipRust=true

# 完整 APK（默认 arm64-v8a）
gradlew.bat -p android :app:assembleDebug

# 指定 ABI 或启用 Vulkan 后端
gradlew.bat -p android :app:assembleDebug -PrustAbis=x86_64
gradlew.bat -p android :app:assembleDebug -Pvulkan=true
```

### 4. 配对手机

1. 手机与 PC 连接同一局域网；
2. 打开 PC 控制台的「设备」页，显示配对二维码；
3. 在手机 App 中扫码（或手动填写地址与配对令牌）；
4. 配对成功后手机自动注册上线，之后断线会自动重连。

完整的开发环境搭建（Node 22 + pnpm、Tauri CLI、Android SDK/NDK 等）见 [docs/development.md](docs/development.md)。

## 配置

配置文件：`~/.bicycle/config.toml`（不存在时自动生成默认值）。完整字段见 [core/crates/router/src/config.rs](core/crates/router/src/config.rs)，常用示例：

```toml
bind = "0.0.0.0"          # 监听所有网卡，手机才能连进来
port = 8443              # HTTP API
worker_port = 8444       # 手机 gRPC
tls = true               # worker 链路 TLS（仅调试时可关闭）
http_tls = false         # HTTP API 也走 TLS（生产建议开启或由反向代理终结 TLS）
router_name = "Bicycle Router"
mdns = true
udp_discovery = true

[repo]
path = "D:/models"       # 模型仓库目录
max_size_gb = 200

[worker]
default_ctx = 8192       # 默认上下文长度
switch_busy_policy = "drain"  # drain | cancel | queue

[pairing]
approval = "ask"         # 发现式首次配对：ask | allow | deny
approval_timeout_secs = 120

[api]
# key = "sk-..."         # 旧式单一 key；新 key 建议在 UI 里创建
max_body_mb = 16
default_max_tokens = 4096
ttft_timeout_secs = 1800 # 等待 prefill 与首个 token 的最长时间
token_timeout_secs = 300 # 两个 token 之间的最大间隔

[api.sampling]
temperature = 0.8
top_p = 0.95
top_k = 40
repeat_penalty = 1.1

[log]
level = "info"
file = true              # 同时写入 ~/.bicycle/logs/router.<日期>
max_files = 7

# 小模型任务路由（model = "auto"）
# [routing]
# enabled = true
# classifier_model = "qwen2.5-0.5b-instruct-q4_k_m"
# default_model = "qwen2.5-7b-instruct-q4_k_m"

# 外部上游 provider 转接（OpenAI / Anthropic 兼容）
# [[upstreams]]
# name = "openai"
# kind = "openai"
# base_url = "https://api.openai.com"
# api_key_env = "OPENAI_API_KEY"
# models = ["gpt-4o-mini"]
```

其他服务配置：

- Local Worker：`~/.bicycle/local-worker.toml`，见 [core/examples/local-worker.toml](core/examples/local-worker.toml)
- Agent：`~/.bicycle/agent.toml`，见 [desktop/examples/agent.toml](desktop/examples/agent.toml)
- KB 服务：`~/.bicycle/kb.toml`，见 [desktop/examples/kb.toml](desktop/examples/kb.toml)
- Router 完整示例：[core/examples/config.toml](core/examples/config.toml)

## 使用示例

以下示例假设 router 运行在 `http://127.0.0.1:8443`。API key 在控制台「API 密钥」页创建（格式 `sk-bicycle-…`）；未创建任何 key 时 `/v1` 在开发模式下保持开放。

### 列出可用模型

```bash
curl http://127.0.0.1:8443/v1/models \
  -H "Authorization: Bearer sk-bicycle-..."
```

只列出在线设备已加载（在内存中运行）的模型，设备端未加载的模型不会出现在这里；`?all=true` 返回整个仓库，`?downloaded=true` 只保留 PC 已有权重的模型。

### 对话补全

```bash
curl http://127.0.0.1:8443/v1/chat/completions \
  -H "Authorization: Bearer sk-bicycle-..." \
  -H "Content-Type: application/json" \
  -d '{
    "model": "phi-4-mini-instruct-q4_k_m",
    "messages": [
      {"role": "system", "content": "你是一个简洁的中文助手。"},
      {"role": "user", "content": "用一句话解释什么是 KV cache。"}
    ]
  }'
```

### 流式输出（SSE）

```bash
curl -N http://127.0.0.1:8443/v1/chat/completions \
  -H "Authorization: Bearer sk-bicycle-..." \
  -H "Content-Type: application/json" \
  -d '{
    "model": "phi-4-mini-instruct-q4_k_m",
    "messages": [{"role": "user", "content": "写一首关于自行车的短诗"}],
    "stream": true
  }'
```

### Python（OpenAI SDK）

```python
from openai import OpenAI

client = OpenAI(
    base_url="http://127.0.0.1:8443/v1",
    api_key="sk-bicycle-...",
)

stream = client.chat.completions.create(
    model="phi-4-mini-instruct-q4_k_m",
    messages=[{"role": "user", "content": "你好，介绍一下你自己"}],
    stream=True,
)
for chunk in stream:
    if chunk.choices and chunk.choices[0].delta.content:
        print(chunk.choices[0].delta.content, end="", flush=True)
```

可运行版本见 [core/examples/openai_chat.py](core/examples/openai_chat.py)。

### Python（Anthropic SDK）

```python
import anthropic

client = anthropic.Anthropic(
    base_url="http://127.0.0.1:8443",
    api_key="sk-bicycle-...",
)

message = client.messages.create(
    model="phi-4-mini-instruct-q4_k_m",
    max_tokens=512,
    messages=[{"role": "user", "content": "你好，介绍一下你自己"}],
)
print(message.content[0].text)
```

`POST /v1/messages` 支持非流式与 `stream=True` SSE；`system`、`stop_sequences`、`metadata.user_id` 等字段语义与 Anthropic API 一致，详见 [docs/http-api.md](docs/http-api.md)。

### 会话（Conversations API）

```bash
# 创建会话
curl http://127.0.0.1:8443/v1/conversations \
  -H "Authorization: Bearer sk-bicycle-..." \
  -H "Content-Type: application/json" \
  -d '{"metadata": {"title": "调试会话"}}'

# 追加消息
curl http://127.0.0.1:8443/v1/conversations/<conversation_id>/items \
  -H "Authorization: Bearer sk-bicycle-..." \
  -H "Content-Type: application/json" \
  -d '{"role": "user", "content": [{"type": "input_text", "text": "继续上个话题"}]}'
```

在 `/v1/chat/completions` 中带上 `conversation_id`（或 `session_id`）即可复用历史。`/v1/responses`、`/v1/completions`、`/v1/embeddings`、Anthropic `/v1/messages` 与 `/control/*` 完整端点表见 [docs/http-api.md](docs/http-api.md)。

### 知识库服务

```bash
# 提交文档（KB 服务独立 token，默认地址由桌面启动器提供）
curl http://127.0.0.1:8446/control/kb/collections \
  -H "Authorization: Bearer <kb-token.json 中的 token>" \
  -H "Content-Type: application/json" \
  -d '{"name": "handbook"}'

# 带引用问答（使用 KB 服务地址）
curl http://127.0.0.1:8446/v1/kb/query \
  -H "Authorization: Bearer <kb-token.json 中的 token>" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "phi-4-mini-instruct-q4_k_m",
    "collection_id": "<collection_id>",
    "query": "如何处理模型同步失败？"
  }'
```

KB 服务的入库流程与接口细节见 [docs/kb-assistant.md](docs/kb-assistant.md)，Agent 会话与工作区接口见 [docs/llm-agent.md](docs/llm-agent.md)。

## 目录结构

```
bicycle/
├── core/                  # 独立 Cargo workspace：协议、Router、Worker、llama.cpp FFI
│   ├── crates/
│       ├── protocol/      # gRPC protobuf、OpenAI/Anthropic 线格式、共享工具/GBNF/预算、TLS 与配对协议
│       ├── local-worker/  # PC 本机 Worker 独立进程（bicycle-local-worker），复用 worker-core + worker-llama
│       ├── router/        # PC 路由端（bicycle-router）：领域服务 + 薄 HTTP 适配层
│       │   └── src/
│       │       ├── state.rs   # 共享 AppState（HTTP 组合根注入，提供各领域 Context）
│       │       ├── server.rs  # 组合根：装配各服务并启动监听
│       │       ├── control/   # 控制面领域：access/（配对、API Key）、models/（仓库、下载）、nodes/（发现、注册、worker_link、调度）
│       │       ├── inference/ # 推理领域：路由/放置与流式 pump（chat.rs）、embeddings.rs、SLM 路由、GBNF、tools.rs、upstream/
│       │       ├── conversations/ # 仅 /v1 会话领域：store.rs（sessions.db）+ service.rs（单飞锁）
│       │       └── api/       # 薄传输适配层：v1/、control/、public.rs + auth.rs / errors.rs / sse.rs
│       ├── worker-core/   # 手机端 Rust：同步、存储、状态机、队列、KV、Engine 抽象
│       ├── worker-llama/  # LlamaEngine：llama.cpp 的 Engine 实现与聊天模板渲染
│       ├── worker-android/# Android JNI 桥
│       └── llama-sys/     # llama.cpp / GGUF 原始 FFI 绑定（CMake + bindgen）
│   └── examples/          # Router / Local Worker 配置与 OpenAI 兼容 /v1 调用示例
├── desktop/               # Tauri v2 极薄外壳（src-tauri）+ React 19 前端（src/）+ 上层产品 crate
│   ├── crates/
│   │   ├── llm/           # 独立 LLM/agent core（lib）+ bicycle-llm（bin，CLI/TUI），仅依赖 protocol
│   │   ├── kb/            # 知识库 core + 可选 service feature（bicycle-kb-service、/control/kb/*、/v1/kb/query）
│   │   └── agent/         # PC 客户端 Agent 服务（bicycle-agent lib + bin、agent.db、工作区与工具循环）
│   ├── evals/kb/          # 知识库助手回归评测语料与数据集
│   └── examples/          # Agent / KB 配置与调用示例
├── android/               # Gradle 工程：Compose UI、前台服务、通知、权限、NSD、AIDL
├── docs/                  # 架构、协议、API、Agent/KB、Android App 等文档
└── third_party/llama.cpp  # 固定的 llama.cpp v1.2.0（未提交，见 docs/llama-cpp.md）
```

## 文档

| 文档 | 内容 |
|---|---|
| [ARCHITECTURE.md](ARCHITECTURE.md) | 当前系统架构总览、目录依赖、进程模型与通信协议 |
| [AGENTS.md](AGENTS.md) | 开发者与 AI Agent 协作规范、常用命令与踩坑点 |
| [docs/development.md](docs/development.md) | 开发环境搭建：Node 22 + pnpm、Rust、Tauri CLI、Android Studio |
| [docs/router-agent-split.md](docs/router-agent-split.md) | Router 与 PC 客户端 Agent / KB / Local Worker 拆分设计与边界约束 |
| [docs/model-lifecycle.md](docs/model-lifecycle.md) | 模型仓库、同步与配额/LRU、运行隔离、切换与温控策略 |
| [docs/roadmap.md](docs/roadmap.md) | 硬件约束、容量估算、V1–V3 路线图与已决设计记录 |
| [docs/android-app.md](docs/android-app.md) | Android App 页面结构、状态流、依赖与目录 |
| [docs/android-release-signing.md](docs/android-release-signing.md) | Android 发布签名配置与校验规范 |
| [docs/http-api.md](docs/http-api.md) | HTTP API、三层鉴权、API key 设计、会话映射、上游转接 |
| [docs/worker-protocol.md](docs/worker-protocol.md) | Worker ↔ Router gRPC 协议 |
| [docs/chat-sessions.md](docs/chat-sessions.md) | Router `/v1` 会话与消息存储、Agent 会话拆分 |
| [docs/kb-assistant.md](docs/kb-assistant.md) | 私有知识库助手：入库、检索、带引用回答与工具路线 |
| [docs/llm-agent.md](docs/llm-agent.md) | 独立 LLM/agent core：crate 边界、小模型上下文工程、Router 接入 |
| [docs/llama-cpp.md](docs/llama-cpp.md) | llama.cpp 集成与绑定范围 |

## 常见问题

- **手机连不上 / 设备不在线**：确认同一局域网、PC 防火墙放行 `8443/8444`（首次运行会弹授权），必要时关闭 AP 隔离/访客网络。mDNS 被屏蔽时可在手机端手动填写地址，或依赖 UDP 广播兜底。
- **`/v1` 返回 401**：已在控制台创建过 API key，请求需带 `Authorization: Bearer <key>`。即使删光 key 也不会回到开放模式（`api_keys.json` 的 `require_auth`）。
- **`/v1/models` 为空**：默认只列出在线设备已加载的模型（已下载到磁盘但未加载的模型不列出）。先在手机端加载模型，或用 `?all=true` 查看整个仓库。
- **PC 控制台提示 Agent / KB 服务不可用**：桌面启动器会随 Router 一起拉起 Agent 与 KB 服务并注入 runtime-only API key；确认 `~/.bicycle/agent.toml`、`~/.bicycle/kb.toml` 配置无误，或单独运行对应二进制排查日志。Agent / KB 各自使用独立 token（`agent-token.json` / `kb-token.json`），不能复用 Router 配对令牌。
- **本地嵌入或 PC 本机推理不可用**：确认存在 `bicycle-local-worker` 可执行文件（Tauri 启动器优先从同目录 spawn；debug 开发构建还会在本仓库内查找 `core/target/{debug,release}/`），检查 `~/.bicycle/local-worker.toml` 与回环 gRPC 端口；默认仅上报嵌入模型，需要聊天模型时设置 `embedding_only = false` 或传 `--all-models`。
- **修改端口后手机连不上**：重新配对或让手机端自动发现新地址；二维码里携带了地址与令牌。

## 许可

Rust 代码遵循 `MIT OR Apache-2.0`（见各 crate 的 `Cargo.toml`）。llama.cpp 及其子模块遵循其上游许可证。
