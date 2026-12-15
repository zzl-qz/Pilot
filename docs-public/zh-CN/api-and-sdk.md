# API、Schema 与 SDK

[English](../api-and-sdk.md) | [简体中文](api-and-sdk.md)

> 最后更新：2026-12-15

`pilot-server`（默认监听 `http://127.0.0.1:9999`）对外提供三类互补的程序化接口，并配套由代码自动生成的 OpenAPI / JSON Schema 以及零外部依赖的 TypeScript 与 Python SDK。

---

## 1. 接口架构

```mermaid
flowchart LR
    Client["Web / 桌面 / 移动端 / 自定义脚本"] -->|"REST JSON (/api/...)"| REST["按领域分包的 REST 控制器"]
    Client -->|"SSE 游标流"| SSE["会话与浏览器事件流"]
    Client -->|"JSON-RPC 2.0 (POST /api/rpc)"| RPC["RpcController + RpcDispatcher"]
    RPC -->|"GET /api/rpc/methods"| Disc["实时方法发现"]
    RPC -->|"GET /api/rpc/types.d.ts"| TS["实时 TsEmitter 类型声明"]
    RPC -->|"plugins.load / unload"| Ext["ExternalPluginService (stdio JSON-RPC 2.0)"]
    JavaSrc["Java 源码 + config/schema-types.json"] -->|"node scripts/gen-schema.mjs"| Schemas["schema/openapi.json + schema/events.schema.json"]
    Schemas -->|"自动生成"| SDKs["sdk/ts + sdk/python"]
```

---

## 2. 认证与请求护栏

- **本机模式（`PILOT_SECURITY_MODE=local`，默认）**：仅接受本机回环请求（`localhost`、`127.0.0.1`、`::1`），无需令牌。
- **令牌模式（`PILOT_SECURITY_MODE=token`）**：
  - 标准 HTTP / JSON-RPC 请求须携带 `Authorization: Bearer <PILOT_SECURITY_TOKEN>`；
  - 浏览器原生 `EventSource` SSE 连接（无法附加自定义请求头）可通过 `?token=<PILOT_SECURITY_TOKEN>` 鉴权，并应同时严格配置 `PILOT_SECURITY_ALLOWED_ORIGINS` 与 `PILOT_SECURITY_ALLOWED_HOSTS`。
- **限流与审计**：默认 API 限流为每分钟 `600` 次（`PILOT_SECURITY_RATE_LIMIT`），访问审计日志默认开启（`PILOT_SECURITY_AUDIT=true`）。

---

## 3. REST API 概览

`pilot-server` 按领域包（`com.pilot.server.<domain>.*`）组织全部 REST 控制器，完整 OpenAPI 3.1.0 规格发布于 [`schema/openapi.json`](../../schema/openapi.json)（覆盖 40 余个领域前缀、393 条路径）。

### 高频接口分组

| 领域 | 代表接口 |
| --- | --- |
| **健康检查、用量与诊断** | `GET /api/health`、`GET /api/metrics`、`GET /api/usage`、`GET /api/diagnostics/export?sessionId=...` |
| **项目与工作区** | `GET/POST /api/projects`、`PATCH /api/projects/{id}`、`PUT /api/projects/{id}/security-preset`、`GET /api/workspaces/...` |
| **会话、消息与队列** | `GET/POST /api/sessions`、`POST /api/sessions/{id}/messages`、`GET /api/sessions/{id}/events`（SSE）、`GET/PUT /api/sessions/{id}/sandbox-mode`、`/api/sessions/{id}/queue` |
| **审批与提问** | `POST /api/approvals/...`、`POST /api/questions/...` |
| **验证、完成凭证与胶囊** | `GET /api/sessions/{id}/completion`、`GET /api/sessions/{id}/completion/markdown`、`POST /api/sessions/{id}/completion/verify`、`GET /api/sessions/{id}/capsule`、`POST /api/projects/{id}/capsules` |
| **浏览器运行时与控制** | `GET/PUT /api/settings/browser`、`POST /api/settings/browser/probe-ego`、`POST /api/settings/browser/probe-cdp`、`GET /api/sessions/{id}/browser/status`、`GET /api/sessions/{id}/browser/stream`（SSE）、`POST /api/sessions/{id}/browser/stop-control` |
| **技能、MCP 与插件** | `GET /api/skills`、`GET /api/mcp/...`、`GET /api/plugins/...`、`GET /api/maintenance/contracts`、`GET /api/maintenance/plugin-compat` |
| **全局设置与沙箱** | `GET /api/settings`、`PUT /api/settings/sandbox`、`GET/PUT /api/settings/browser`、`/api/permission-rules` |
| **定时任务、流水线与移动** | `/api/schedules`、`/api/automation`、`/api/pipelines`、`/api/mobile`、`/api/worktrees` |

---

## 4. Server-Sent Events（SSE）、消息块 v3 与游标重放

会话事件流采用 **助手消息块模型 v3（`protocol=3`）**，按单调递增序号推送不可变 `EventEnvelope` 载荷（完整定义见 [`schema/events.schema.json`](../../schema/events.schema.json)），并向后兼容 v2 消费端：

- **类型化分块流式输出（`protocol=3`）**：助手回复以结构化块（`assistant.block` 与 `assistant.block.preview`）推送，原生支持块级搜索、引用、生成式 UI 沙箱卡片与书签，无需反复重解析整段文本。
- **标准 SSE 心跳帧**：长时间模型思考与验证期间定期发送标准 `event:heartbeat` 保活帧，避免反向代理与浏览器触发 45 秒误判断连超时。

标准事件类型（在 TypeScript 中导出为 `PilotEventType`，在 Python 中导出为 `EVENT_TYPES`）：
- **运行生命周期**：`run.started`、`run.usage`、`model.request`、`model.phase`、`execution.updated`、`run.steered`、`run.continued`、`run.retrying`、`run.failed`、`run.cancelled`、`run.completed`、`run.ended`
- **助手输出与规划**：`assistant.block`、`assistant.block.preview`、`plan.updated`、`hypothesis.updated`、`context.compacted`、`pipeline.updated`
- **工具、审批与子代理**：`tool.started`、`tool.completed`、`approval.required`、`approval.resolved`、`subagent.started`、`subagent.finished`

断线重连时携带已处理的最新序列游标，服务端即从 SQLite WAL 精准补齐断线期间遗漏的事件，不丢不重。

### 无头 CLI 与 ACP 执行桥接
- **无头 CLI（`scripts/pilot-cli.mjs`）**：在 `status`、`open` 与后台 `daemon` 生命周期命令之外支持 `exec` / `-p` 非交互执行，实时流式输出进度并按任务验收结果返回退出码。
- **ACP 执行桥接**：内置 Agent Client Protocol（ACP）执行链路（`17aef691`），允许兼容的外部编辑器与 Agent 宿主将受监督任务委派给 Pilot 服务端运行时。

---

## 5. 统一 JSON-RPC 2.0 入口（`/api/rpc`）

`RpcController` 默认启用（`pilot.wire.rpc-enabled=true`），在 REST 之外提供精简、可自省的 JSON-RPC 2.0 入口：

| 端点 | 用途 |
| --- | --- |
| `POST /api/rpc` | 分发 JSON-RPC 2.0 调用（`{"jsonrpc":"2.0","id":1,"method":"...","params":{}}`） |
| `GET /api/rpc/methods` | 实时返回已注册方法目录与参数 Schema（也可调用 `rpc.discover`） |
| `GET /api/rpc/types.d.ts` | 由 `pilot-kit` 的 `TsEmitter` 实时生成的 TypeScript 类型声明 |

### 内置 RPC 方法

| 方法名 | 参数 | 说明 |
| --- | --- | --- |
| `rpc.discover` | *（无）* | 返回所有已注册方法与参数元数据 |
| `sessions.list` | `offset`、`limit`（`1..200`，默认 `50`）、`includeArchived` | 分页返回会话摘要（`PageResult<SessionSummary>`） |
| `sessions.get` | `sessionId` *（必填）* | 查询单个会话摘要 |
| `projects.list` | *（无）* | 列出全部项目及其绑定的工作区目录 |
| `system.health` | *（无）* | 查询存储健康快照 |
| `plugins.list` | *（无）* | 列出已加载的进程外外部插件及加载错误 |
| `plugins.load` | `manifestPath` *（必填）*、`workdir` *（可选）* | 动态加载或热重载外部 stdio 插件 |
| `plugins.unload` | `pluginId` *（必填）* | 卸载外部插件并终止其子进程 |

---

## 6. 自动生成的 TypeScript 与 Python SDK

Pilot 直接从 Java 源码与 [`config/schema-types.json`](../../config/schema-types.json) 生成零第三方依赖的客户端 SDK：

```sh
# 重新生成 schema/openapi.json、schema/events.schema.json、sdk/ts/ 与 sdk/python/
node scripts/gen-schema.mjs

# 漂移校验（CI 强制检查——若仓库内 Schema 或 SDK 过期则返回非零退出码）
node scripts/gen-schema.mjs --check
```

### TypeScript（`sdk/ts/pilot-client.generated.ts`）

需 Node 22+（直接使用内置全局 `fetch`，零外部依赖）：

```ts
import { PilotClient } from './sdk/ts/pilot-client.generated.ts';

const client = new PilotClient({
  baseUrl: 'http://127.0.0.1:9999',
  token: process.env.PILOT_SECURITY_TOKEN, // 本机模式可省略
});

const health = await client.health();
const page = await client.listSessions({ offset: 0, limit: 20 });
const projects = await client.listProjects();
const methods = await client.discover();
```

### Python（`sdk/python/pilot_client_generated.py`）

仅使用 Python 标准库（`urllib.request`、`dataclasses`，无需安装第三方包）：

```python
from sdk.python.pilot_client_generated import PilotClient, EVENT_TYPES

client = PilotClient(base_url="http://127.0.0.1:9999")
print(client.health())
sessions = client.list_sessions(offset=0, limit=20)
projects = client.list_projects()
```

---

## 7. 进程外插件（`ext.plugin_host@1`）

在技能、钩子与 MCP 服务器之外，Pilot 还支持由契约 `ext.plugin_host@1` 约束的跨进程 **stdio JSON-RPC 2.0 插件**。参考实现位于 [`examples/plugins/hello-ts/`](../../examples/plugins/hello-ts/) 与 [`examples/plugins/hello-py/`](../../examples/plugins/hello-py/)。

`manifest.json` 示例：

```json
{
  "id": "hello-ts",
  "version": "1.0.0",
  "command": ["node", "${pluginDir}/plugin.mjs"],
  "requires": ["ext.plugin_host@1"],
  "permissions": ["read_only"],
  "timeoutSeconds": 10
}
```

通过 `/api/rpc` 动态加载插件：

```sh
curl -s http://127.0.0.1:9999/api/rpc \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"plugins.load","params":{"manifestPath":"/abs/path/to/examples/plugins/hello-ts/manifest.json"}}'
```

外部插件同样受 Pilot 的契约校验、超时上限与工作区权限策略约束。

---

## 相关文档

- [插件契约](plugin-contracts.md) — 全部 15 条已发布能力契约清单
- [MCP 信任模型](design-mcp-trust.md) — 安全接入外部 MCP 服务器
- [完成凭证、策略与任务交接](completion-capsule.md) — 完成凭证与交接胶囊 REST 接口
- [配置参考](configuration.md) — 安全模式、令牌、Origin 白名单与限流参数
- [系统架构概览](architecture.md) — `pilot-kit`、`pilot-core` 与 `pilot-server` 的接口装配关系
