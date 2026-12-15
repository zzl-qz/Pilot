# pilot-server

> Spring Boot 4.0.9 runtime host (`com.pilot:pilot-server`): domain-grouped REST/SSE/JSON-RPC APIs, SQLite WAL event store, crash recovery, multi-agent orchestration, schedules, browser/Ego Lite bridge, and mobile supervision.

[← Repository Root](../README.md) · [Onboarding Map](../ONBOARDING.md) · [Configuration Reference](../docs-public/configuration.md) · [API & SDK Reference](../docs-public/api-and-sdk.md)

---

## Responsibility

`pilot-server` wires `pilot-core` into a durable local server (default `127.0.0.1:9999`) that serves the embedded `pilot-web` bundle and coordinates all persistent state, background runs, external bridges, and security boundaries:

- **Durable Persistence (`store/`)**: SQLite WAL (`sqlite-jdbc 3.50.3.0`) with versioned migrations, FTS5 search indexing, transactional history edits, and monotonic event sequences.
- **Session & Run Lifecycle (`session/`, `agent/`, `run/`)**: REST message submission, durable idempotent submission receipts, SSE `protocol=2` cursor replay (`SessionHistoryController`), active-run sleep prevention, crash takeover, and context maintenance (`AgentRunService`, `AgentRunPreparation`).
- **Browser Runtime & Ego Lite (`browser/`, `run/BrowserMode.java`)**: Manages the Playwright sidecar, live mirror SSE, `Take Control / Stop` lock preemption, and per-turn `/ego-browser` routing (`BrowserRuntime.forEgoSession()` → `EgoBrowserBackend` with `releaseTurnControl()`).
- **Skills, MCP & Plugins (`skill/`, `mcp/`, `plugin/`, `ext/`)**: Loads built-in, project, user, and external compatible skill directories (`pilot.skills.discover-user-compat`, default `true`), manages MCP SHA-256 trust & connection testing, and supervises hot-loadable stdio plugins.
- **Multi-Agent, Schedules & IDE (`multi/`, `schedule/`, `ide/`, `terminal/`, `git/`)**: Parallel subagent execution with git worktree isolation, 5-field Cron scheduler, inline IDE file/diff/LSP services, and PTY terminal (`pty4j 0.14.0`).
- **Security & Operations (`security/`, `maintenance/`, `observability/`, `mobile/`, `desktop/`)**: Loopback/token auth, origin/host enforcement, rate limiting, sanitized diagnostics export (`/api/diagnostics/export`), snapshot retention, and mobile `iroh` bridge supervision.

## Package Layout

REST controllers are organized by domain package under `com.pilot.server.<domain>.*` (there is no centralized `controller` package):

```text
pilot-server/
├── src/main/java/com/pilot/server/
│   ├── PilotServerApplication.java   Spring Boot entry point
│   ├── agent/                        AgentRunService, AgentRunPreparation, context maintenance
│   ├── browser/                      BrowserRuntime, EgoBrowserBackend, BrowserControlService
│   ├── config/                       Spring Boot configuration & @ConfigurationProperties
│   ├── ide/                          Inline IDE file tree, diff, preview & LSP 3.17 services
│   ├── mcp/                          MCP server configuration, testing & trust store endpoints
│   ├── mobile/                       MobileConnectionService, receipts & remote pairing bridge
│   ├── multi/                        SubagentService, BrowserSubagentTool & worktree isolation
│   ├── rpc/                          RpcController (/api/rpc JSON-RPC 2.0 endpoint)
│   ├── run/                          RunRegistry, BrowserMode, checkpoints & recovery
│   ├── schedule/                     5-field Cron scheduled tasks
│   ├── security/                     Loopback/token filters, origin checks & audit logging
│   ├── session/                      SessionController, history/SessionHistoryController (SSE)
│   ├── skill/                        SkillService & external compat directory discovery
│   ├── store/                        SQLite WAL repositories, migrations & FTS5 indexing
│   └── ...                           attachment, completion, desktop, git, memory, model,
│                                     notifications, observability, permission, results,
│                                     settings, ssh, terminal, tool, usage, validation, voice, workspace
└── src/main/resources/
    ├── application.yaml              Default runtime config (127.0.0.1:9999, profile: local)
    ├── browser/                      Server browser bridge assets
    ├── remote-connect.html           Mobile remote pairing helper page
    └── searxng/                      Optional local SearXNG configuration
```

## Configuration Defaults

Key defaults in `src/main/resources/application.yaml` (override via environment variables or gitignored `application-local.yaml`):

| Property | Env Variable | Default |
| --- | --- | --- |
| `server.address` / `server.port` | `PILOT_SERVER_ADDRESS` | `127.0.0.1` / `9999` |
| `pilot.data.dir` | `PILOT_DATA_DIR` | `${user.dir}/.pilot` |
| `pilot.agent.workspace` | `PILOT_WORKSPACE` | `${user.dir}` |
| `pilot.agent.permission-mode` | `PILOT_PERMISSION_MODE` | `AUTO` (`READ_ONLY` / `ASK` / `AUTO_EDIT` / `AUTO`) |
| `pilot.security.mode` | `PILOT_SECURITY_MODE` | `local` (`local` / `token`) |
| `pilot.skills.discover-user-compat` | `PILOT_SKILLS_DISCOVER_USER_COMPAT` | `true` |
| `pilot.execution.isolation` | `PILOT_EXECUTION_ISOLATION` | `local` (`local` / `container`) |

## Build, Run & Test Commands

Run from the repository root (requires JDK 25):

```sh
# Full build & verify (includes pilot-web frontend build)
sh mvnw -B -ntp verify                       # macOS / Linux
.\mvnw.cmd -B -ntp verify                    # Windows

# Fast backend-only test cycle (skips frontend build)
sh mvnw -B -ntp -pl pilot-core,pilot-server -DskipFrontend=true test

# Run server directly via Spring Boot plugin
sh mvnw -pl pilot-server spring-boot:run

# Sync generated schemas & SDKs after changing DTOs, events, or RPC methods
node scripts/gen-schema.mjs
node scripts/gen-schema.mjs --check
```

## Related Documentation

- [Configuration Reference](../docs-public/configuration.md)
- [Deployment & Operations](../docs-public/deployment-and-operations.md)
- [API & SDK Reference](../docs-public/api-and-sdk.md)
- [Reliability & Recovery](../docs-public/reliability.md)
- [Browser Automation & Ego Lite](../docs-public/browser-automation.md)
