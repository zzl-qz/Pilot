# API, Schemas & SDKs

[English](api-and-sdk.md) | [简体中文](zh-CN/api-and-sdk.md)

> Last updated: 2026-12-15

Pilot exposes three complementary programmatic interfaces on `pilot-server` (default `http://127.0.0.1:9999`), backed by machine-generated OpenAPI/JSON schemas and zero-dependency TypeScript and Python SDKs.

---

## 1. Interface Architecture

```mermaid
flowchart LR
    Client["Web / Desktop / Mobile / Custom Scripts"] -->|"REST JSON (/api/...)"| REST["Domain REST Controllers"]
    Client -->|"SSE Cursor Stream"| SSE["Session & Browser Event Streams"]
    Client -->|"JSON-RPC 2.0 (POST /api/rpc)"| RPC["RpcController + RpcDispatcher"]
    RPC -->|"GET /api/rpc/methods"| Disc["Live Method Discovery"]
    RPC -->|"GET /api/rpc/types.d.ts"| TS["Live TsEmitter Declarations"]
    RPC -->|"plugins.load / unload"| Ext["ExternalPluginService (stdio JSON-RPC 2.0)"]
    JavaSrc["Java Sources + config/schema-types.json"] -->|"node scripts/gen-schema.mjs"| Schemas["schema/openapi.json + schema/events.schema.json"]
    Schemas -->|"auto-generated"| SDKs["sdk/ts + sdk/python"]
```

---

## 2. Authentication & Request Guards

- **Local mode (`PILOT_SECURITY_MODE=local`, default)**: Accepts loopback requests (`localhost`, `127.0.0.1`, `::1`) without a token.
- **Token mode (`PILOT_SECURITY_MODE=token`)**:
  - Standard HTTP/JSON-RPC requests send `Authorization: Bearer <PILOT_SECURITY_TOKEN>`.
  - Browser `EventSource` SSE connections (which cannot attach custom headers) may pass `?token=<PILOT_SECURITY_TOKEN>` alongside strict `PILOT_SECURITY_ALLOWED_ORIGINS` and `PILOT_SECURITY_ALLOWED_HOSTS`.
- **Rate limiting**: Default `600` requests/minute (`PILOT_SECURITY_RATE_LIMIT`); audit logging enabled by default (`PILOT_SECURITY_AUDIT=true`).

---

## 3. REST API Overview

`pilot-server` organizes its REST controllers by domain package under `com.pilot.server.<domain>.*` and publishes its full OpenAPI 3.1.0 specification in [`schema/openapi.json`](../schema/openapi.json) (393 paths across 40+ domain prefixes).

### High-Frequency Endpoint Groups

| Domain | Representative Endpoints |
| --- | --- |
| **Health, Usage & Observability** | `GET /api/health`, `GET /api/metrics`, `GET /api/usage`, `GET /api/diagnostics/export?sessionId=...` |
| **Projects & Workspaces** | `GET/POST /api/projects`, `PATCH /api/projects/{id}`, `PUT /api/projects/{id}/security-preset`, `GET /api/workspaces/...` |
| **Sessions, Messages & Queues** | `GET/POST /api/sessions`, `POST /api/sessions/{id}/messages`, `GET /api/sessions/{id}/events` (SSE), `GET/PUT /api/sessions/{id}/sandbox-mode`, `/api/sessions/{id}/queue` |
| **Approvals & Questions** | `POST /api/approvals/...`, `POST /api/questions/...` |
| **Verification, Completion & Capsules** | `GET /api/sessions/{id}/completion`, `GET /api/sessions/{id}/completion/markdown`, `POST /api/sessions/{id}/completion/verify`, `GET /api/sessions/{id}/capsule`, `POST /api/projects/{id}/capsules` |
| **Browser Runtime & Control** | `GET/PUT /api/settings/browser`, `POST /api/settings/browser/probe-ego`, `POST /api/settings/browser/probe-cdp`, `GET /api/sessions/{id}/browser/status`, `GET /api/sessions/{id}/browser/stream` (SSE), `POST /api/sessions/{id}/browser/stop-control` |
| **Skills, MCP & Plugins** | `GET /api/skills`, `GET /api/mcp/...`, `GET /api/plugins/...`, `GET /api/maintenance/contracts`, `GET /api/maintenance/plugin-compat` |
| **Settings & Sandbox** | `GET /api/settings`, `PUT /api/settings/sandbox`, `GET/PUT /api/settings/browser`, `/api/permission-rules` |
| **Schedules, Pipelines & Mobile** | `/api/schedules`, `/api/automation`, `/api/pipelines`, `/api/mobile`, `/api/worktrees` |

---

## 4. Server-Sent Events (SSE), Message Blocks v3 & Cursor Replay

Session event streams deliver immutable, monotonically sequenced `EventEnvelope` payloads defined in [`schema/events.schema.json`](../schema/events.schema.json) using the **Assistant Message Block Model v3 (`protocol=3`)**, while remaining backward-compatible with v2 stream consumers:

- **Typed Block Streaming (`protocol=3`)**: Assistant output streams as structured blocks (`assistant.block` and `assistant.block.preview`) supporting block-level search, citations, Generative UI sandbox cards, and bookmarks without reparsing monolithic text blobs.
- **Standard SSE Heartbeats**: Long-running thinking and verification steps emit standard `event:heartbeat` keepalive frames so reverse proxies and browsers do not trigger false 45-second disconnect timeouts.

Canonical event types (also exported as `PilotEventType` in TypeScript and `EVENT_TYPES` in Python):
- **Run lifecycle**: `run.started`, `run.usage`, `model.request`, `model.phase`, `execution.updated`, `run.steered`, `run.continued`, `run.retrying`, `run.failed`, `run.cancelled`, `run.completed`, `run.ended`
- **Assistant & planning**: `assistant.block`, `assistant.block.preview`, `plan.updated`, `hypothesis.updated`, `context.compacted`, `pipeline.updated`
- **Tools, approvals & subagents**: `tool.started`, `tool.completed`, `approval.required`, `approval.resolved`, `subagent.started`, `subagent.finished`

On disconnect, pass the last processed sequence cursor when reconnecting so the server replays only missed events from SQLite WAL without drops or duplicates.

### Headless CLI & ACP Execution Bridge
- **Headless CLI (`scripts/pilot-cli.mjs`)**: Supports non-interactive execution via `exec` / `-p` alongside `status`, `open`, and background `daemon` lifecycle commands, streaming structured progress and exiting with the underlying task verdict code.
- **ACP Execution Bridge**: Pilot includes an Agent Client Protocol (ACP) execution chain (`17aef691`) allowing compatible external editors and agent hosts to delegate supervised runs through Pilot's server runtime.

---

## 5. Unified JSON-RPC 2.0 Endpoint (`/api/rpc`)

Enabled by default (`pilot.wire.rpc-enabled=true`), `RpcController` exposes a compact, introspectable JSON-RPC 2.0 endpoint alongside REST:

| Endpoint | Purpose |
| --- | --- |
| `POST /api/rpc` | Dispatch JSON-RPC 2.0 calls (`{"jsonrpc":"2.0","id":1,"method":"...","params":{}}`) |
| `GET /api/rpc/methods` | Live method catalog with parameter schemas (also callable via `rpc.discover`) |
| `GET /api/rpc/types.d.ts` | Real-time TypeScript declarations emitted by `pilot-kit`'s `TsEmitter` |

### Built-In RPC Methods

| Method | Parameters | Description |
| --- | --- | --- |
| `rpc.discover` | *(none)* | Returns registered methods and parameter metadata |
| `sessions.list` | `offset`, `limit` (`1..200`, default `50`), `includeArchived` | Paginated session summaries (`PageResult<SessionSummary>`) |
| `sessions.get` | `sessionId` *(required)* | Fetch a single session summary |
| `projects.list` | *(none)* | List all projects and bound workspace folders |
| `system.health` | *(none)* | Query storage health snapshot |
| `plugins.list` | *(none)* | List loaded out-of-process external plugins and load errors |
| `plugins.load` | `manifestPath` *(required)*, `workdir` *(optional)* | Dynamically load or hot-reload an external stdio plugin |
| `plugins.unload` | `pluginId` *(required)* | Unload an external plugin and terminate its child process |

---

## 6. Generated TypeScript & Python SDKs

Pilot generates zero-dependency SDKs directly from Java sources and [`config/schema-types.json`](../config/schema-types.json):

```sh
# Regenerate schema/openapi.json, schema/events.schema.json, sdk/ts/, and sdk/python/
node scripts/gen-schema.mjs

# Drift check (used in CI — exits non-zero if checked-in schemas or SDKs are stale)
node scripts/gen-schema.mjs --check
```

### TypeScript (`sdk/ts/pilot-client.generated.ts`)

Requires Node 22+ (uses global `fetch`, zero external dependencies):

```ts
import { PilotClient } from './sdk/ts/pilot-client.generated.ts';

const client = new PilotClient({
  baseUrl: 'http://127.0.0.1:9999',
  token: process.env.PILOT_SECURITY_TOKEN, // omit in local mode
});

const health = await client.health();
const page = await client.listSessions({ offset: 0, limit: 20 });
const projects = await client.listProjects();
const methods = await client.discover();
```

### Python (`sdk/python/pilot_client_generated.py`)

Uses Python standard library (`urllib.request`, `dataclasses`, zero third-party packages):

```python
from sdk.python.pilot_client_generated import PilotClient, EVENT_TYPES

client = PilotClient(base_url="http://127.0.0.1:9999")
print(client.health())
sessions = client.list_sessions(offset=0, limit=20)
projects = client.list_projects()
```

---

## 7. Out-of-Process Plugins (`ext.plugin_host@1`)

Beyond skills, hooks, and MCP servers, Pilot supports cross-process **stdio JSON-RPC 2.0 plugins** governed by contract `ext.plugin_host@1`. Reference implementations live in [`examples/plugins/hello-ts/`](../examples/plugins/hello-ts/) and [`examples/plugins/hello-py/`](../examples/plugins/hello-py/).

Example `manifest.json`:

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

Load and inspect a plugin dynamically via `/api/rpc`:

```sh
curl -s http://127.0.0.1:9999/api/rpc \
  -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"plugins.load","params":{"manifestPath":"/abs/path/to/examples/plugins/hello-ts/manifest.json"}}'
```

External plugins remain subject to Pilot's contract verification, timeout limits, and workspace permission policies.

---

## Related Documentation

- [Plugin Contracts](plugin-contracts.md) — Complete catalog of all 15 published capability contracts
- [MCP Trust Model](design-mcp-trust.md) — Integrating external MCP servers safely
- [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) — Completion & capsule REST endpoints
- [Configuration Reference](configuration.md) — Security mode, tokens, origins, and rate limits
- [Architecture](architecture.md) — How `pilot-kit`, `pilot-core`, and `pilot-server` wire APIs together
