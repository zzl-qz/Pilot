# Pilot Architecture

[English](architecture.md) | [简体中文](zh-CN/architecture.md)

> Last updated: 2026-12-15

Pilot enforces a strict separation between **shared wire/schema primitives (`pilot-kit`)**, **framework-agnostic agent execution contracts (`pilot-core`)**, **stateful persistence, HTTP/SSE/JSON-RPC orchestration, and runtime assembly (`pilot-server`)**, and **multi-surface clients (`pilot-web`, `pilot-desktop`, `pilot-mobile`, CLI/SDKs)**.

---

## 1. System Overview

```mermaid
flowchart TB
    subgraph Clients["Clients (Human-in-the-Loop Surfaces)"]
        Web["React 19 / TypeScript Web UI (pilot-web)"]
        Desktop["Electron 45 Desktop Shell (pilot-desktop)"]
        Mobile["Android Compose Client + iroh 1.1.0 (pilot-mobile)"]
        SDK["CLI & Generated TS / Python SDKs (scripts / sdk)"]
    end

    subgraph Server["pilot-server (Spring Boot 4.0.9 · Java 25)"]
        API["REST API, SSE Cursor Stream & JSON-RPC 2.0 (/api/rpc)"]
        Session["SessionService, RunStarter & Workflow Orchestrator"]
        Store["SQLite WAL Event Store & Pre-Write Snapshots"]
        Val["ValidationLedger, WorkProducts & CompletionBundle"]
        Approval["InMemoryApprovalBroker (Future-based)"]
        BrowserSvc["BrowserRuntime (Playwright / CDP / Ego Lite Bridge)"]
        SkillsSvc["SkillService & PluginBundleService"]
    end

    subgraph Core["pilot-core (Zero-Spring Engine)"]
        Loop["AgentLoop + PreFlightLocator + GoalPolicy"]
        Budget["ContextBudget (4-Tier Hysteresis & Compaction)"]
        Gates["CompletionGate & LintGate"]
        Proto["ModelClient (OpenAI Chat / Responses / Anthropic SSE)"]
        Tools["ToolExecutor + PathValidator + CommandRiskGuard"]
        Sandbox["OsSandbox (Seatbelt / bubblewrap / Windows Restricted Runner)"]
        MCP["McpManager + McpTrustPolicy (SHA-256 Pinning)"]
    end

    subgraph Kit["pilot-kit (Shared Primitives)"]
        Wire["RpcDispatcher, PageResult, Checks & TsEmitter"]
    end

    Web & Desktop & Mobile & SDK <-->|"REST / JSON-RPC + SSE Cursor Replay"| API
    API --> Session
    Session --> Store
    Session --> Approval
    Session --> Loop
    Session --> SkillsSvc
    Loop --> Budget
    Loop --> Proto
    Loop --> Gates
    Loop --> Tools
    Tools --> Sandbox
    Tools --> MCP
    Tools --> BrowserSvc
    Session --> Val
    Val --> Store
    Server --> Kit
    Core --> Kit
```

---

## 2. Module Boundaries

Pilot's Maven reactor builds **four** JVM/web modules, complemented by Electron desktop, Android/Gradle mobile, schemas, and generated SDKs:

| Module / Directory | Stack | Responsibility |
| --- | --- | --- |
| `pilot-kit/` | Java 25 (zero Spring) | Shared utilities (`Checks`, `Copies`), JSON-RPC 2.0 dispatcher (`RpcDispatcher`), pagination (`PageResult`), and schema/TypeScript emitters (`TsEmitter`). |
| `pilot-core/` | Java 25 (zero Spring) | Agent loop, prompt library, 25 built-in skills, context budget/compaction, OpenAI & Anthropic SSE clients, tool contracts, `CodeIndex`/`CodeGraph`, `PathValidator`, `CommandRiskGuard`, `OsSandbox`, `CompletionGate`, `LintGate`, `McpTrustPolicy`, `Contracts`, and `BrowserBackend` / `PlaywrightBackend`. |
| `pilot-server/` | Spring Boot 4.0.9 + SQLite WAL (`sqlite-jdbc` 3.50.3.0) | Domain-packaged controllers (`com.pilot.server.<domain>.*`), durable event store & SSE cursor replay, JSON-RPC `/api/rpc`, crash recovery, approval broker, checkpoints, `ValidationLedger`, completion bundles & capsules, `BrowserRuntime` & `EgoBrowserBackend`, `SkillService`, `ExternalPluginService`, schedules, and diagnostics/backup maintenance. |
| `pilot-web/` | React 19.3 + TypeScript 6 + Vite 6 + Zustand 5 + CodeMirror 6 + StyleX | Modularized workbench (`frontend/src/store/`, `api/`, domain CSS), `plan`/`act` mode bar, composer skill/mode chips, sidebar session status indicators, inline diff approval cards, checkpoint rewind, browser live mirror & replay frame annotator, universal file preview. Built into `pilot-web/src/main/resources/static` and embedded by `pilot-server`. |
| `pilot-desktop/` | Electron 45.2.1 | Single-instance desktop host, strict origin/IPC boundary (`workbench-security.mjs`), system tray, always-on-top approval popouts, sleep prevention, offline reconnect, and JDK 25 `jlink` self-contained release packaging. |
| `pilot-mobile/` | Kotlin 2.2 / Gradle 8.11.1 / Jetpack Compose / iroh 1.1.0 (`:transport`, `:bridge`, `:app`) | Optional P2P/relay encrypted QUIC companion client (`0.2.7-preview`) with idempotent receipt reconciliation and cross-surface validation fingerprints. |
| `schema/` & `sdk/` | OpenAPI 3.1.0, JSON Schema, TS & Python | Machine-generated API & `SessionEvent` contracts (`scripts/gen-schema.mjs`) producing zero-dependency TypeScript (`sdk/ts/`) and Python (`sdk/python/`) clients. |
| `examples/plugins/` | Node.js / Python | Reference out-of-process stdio JSON-RPC plugins (`hello-ts`, `hello-py`) targeting `ext.plugin_host@1`. |

---

## 3. Execution & Verification Lifecycle

Every user turn runs through an auditable, event-sourced pipeline rather than fire-and-forget generation:

```mermaid
sequenceDiagram
    participant User as Client (Web / Desktop / Mobile)
    participant Srv as pilot-server (SQLite WAL + SSE)
    participant Loop as AgentLoop & Harness
    participant Gate as CompletionGate / LintGate
    participant Env as Workspace, Sandbox & Browser

    User->>Srv: POST /api/sessions/{id}/messages (plan or act)
    Srv->>Srv: Persist user message & run.started (seq N)
    Srv-->>User: Stream SSE events (monotonic cursor)
    Loop->>Env: PreFlightLocator + parallel read/search tools
    Loop->>Srv: Request approval if policy requires (ASK / high-risk)
    Srv-->>User: approval.required (with inline Diff preview)
    User->>Srv: Approve / Reject (wakes CompletableFuture)
    Loop->>Env: Pre-write snapshot -> edit_file / run_command / browser_agent
    Loop->>Gate: Candidate finish check (plan items, verification, policy, lint)
    alt Missing verification or lint errors
        Gate-->>Loop: Inject continuation nudge (bounded retries)
    else Verified or boundedly blocked
        Srv->>Srv: Update ValidationLedger & workspace fingerprint
        Srv-->>User: run.completed / run.ended + Completion Bundle
    end
```

---

## 4. Key Architectural Invariants

1. **Event-Sourced Durability & Crash Recovery**
   - State transitions are written to SQLite (WAL mode) as immutable `EventEnvelope` records before broadcast.
   - SSE clients track the last received sequence cursor and replay missed events on reconnect without gaps or duplicates.
   - On abrupt termination (`SIGKILL`) and restart, recovery coordinators (`InterruptedRunRecovery`, `TaskControlRecovery`, `SubagentRecovery`, `GitWorktreesRecovery`) transition orphaned `RUNNING` / `WAITING_APPROVAL` records to `INTERRUPTED` cleanly without blindly re-executing side effects or signaling stale OS PIDs. See [Reliability](reliability.md).

2. **Prefix-Cache-Aware Context Management (`ContextBudget`)**
   - Dual token and character guards with 4-tier hysteresis (`80% / 86% / 90% / 96%`). Below `80%`, message history stays strictly append-only so provider Prompt Caching prefixes remain warm.
   - Two-stage summarization compaction dry-runs local pruning first and preserves active `use_skill` payloads so long runs do not lose loaded instructions mid-task.

3. **Runtime-Native Verification (`ValidationLedger` & `CompletionGate`)**
   - Verification evidence is recorded natively alongside tool executions and bound to workspace file fingerprints (`WorkspaceFingerprint`).
   - Any edit after verification automatically marks prior evidence `STALE`, revoking outdated sign-offs.
   - Workspace `pilot.policy.yaml` rules enforce fail-closed completion gates. See [Verification Approach](verification-approach.md) and [Completion Bundles](completion-capsule.md).

4. **Defense-in-Depth Execution Boundaries**
   - `PathValidator` resolves the deepest existing ancestor with `NOFOLLOW_LINKS` + `toRealPath()` to defeat symlink escapes.
   - `CommandRiskGuard` enforces non-bypassable hard blocks and mandatory confirmations even under `AUTO`.
   - `OsSandbox` wraps `run_command` in macOS Seatbelt, Linux bubblewrap, or the Windows fail-closed restricted-token runner with 3-tier global/project/session sandbox modes (`READ_ONLY`, `WORKSPACE_WRITE`, `FULL_ACCESS`).
   - `McpTrustPolicy` pins `SHA-256(normalized startup config)` and per-tool `toolHash` to block silent rug-pull mutations.
   - `SecretScrubber` masks tokens, provider keys, PEM blocks, and URL credentials across errors, outputs, logs, and diagnostic exports.

5. **Multi-Engine Isolated Browser Runtime (`BrowserRuntime`)**
   - `browser_agent` runs in an isolated subagent context without filesystem, shell, or arbitrary `evaluate` privileges.
   - `BrowserRuntime` cleanly abstracts three backends: managed Playwright Chromium (`builtin`), loopback Chrome/Edge CDP (`cdp`), and local **Ego Lite** (`ego`)—supporting per-turn `/ego-browser` routing (`forEgoSession()`) and automatic turn-end control release (`releaseTurnControl()`) without mutating global browser settings. See [Browser Automation & Ego Lite](browser-automation.md).

---

## Related Documentation

- [PROJECT_TECHNICAL_GUIDE.md](../PROJECT_TECHNICAL_GUIDE.md) — Deep subsystem walkthrough & source-reading roadmap
- [ARCHITECTURE_DECISIONS.md](../ARCHITECTURE_DECISIONS.md) — Architecture Decision Records (ADRs)
- [API, Schemas & SDKs](api-and-sdk.md) — REST, SSE, JSON-RPC 2.0, OpenAPI, and generated SDKs
- [Security & Privacy](security.md) — Permissions, sandboxes, browser privacy, and secret scrubbing
- [Reliability: Persistence, Restart & Soak](reliability.md) — Durability proofs and crash boundaries
