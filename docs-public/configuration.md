# Configuration Reference

[English](configuration.md) | [简体中文](zh-CN/configuration.md)

> Last updated: 2026-12-15

Pilot follows standard Spring Boot configuration precedence with local-first defaults defined in [`pilot-server/src/main/resources/application.yaml`](../pilot-server/src/main/resources/application.yaml).

---

## 1. Configuration Precedence & Files

From highest to lowest precedence for server startup properties:

1. **Command-line arguments** (e.g., `--server.port=10001`, `--pilot.data.dir=/data/pilot`)
2. **JVM system properties** (`-Dpilot.data.dir=...`, `-Dpilot.browser.ego-bin=...`)
3. **Environment variables** (`PILOT_*`)
4. **Profile-specific YAML**: `pilot-server/src/main/resources/application-local.yaml` (active by default via `PILOT_PROFILE=local`; git-ignored so local API keys stay out of version control)
5. **Base defaults**: `pilot-server/src/main/resources/application.yaml`

**Runtime Settings Overrides**: Settings changed through the UI or REST API (such as model presets, browser engine mode, sandbox mode, and permission rules) are persisted in `.pilot/pilot.db` or JSON state files under `.pilot/` and take precedence over static startup defaults at runtime.

### Example `application-local.yaml`

```yaml
pilot:
  model:
    endpoint: https://api.openai.com/v1/chat/completions
    model: gpt-4o-mini
    api-key: sk-your-local-key-never-commit
  agent:
    workspace: /path/to/default-workspace
    permission-mode: ASK
  browser:
    allow-hosts: docs.example.com,*.github.com
```

---

## 2. Environment Variables by Subsystem

### Server, Profile & Launcher

| Variable | YAML Property | Default | Description |
| --- | --- | --- | --- |
| `PILOT_SERVER_ADDRESS` | `server.address` | `127.0.0.1` | Bind address (`127.0.0.1` loopback only; set `0.0.0.0` only with `token` mode and TLS proxy) |
| *(CLI arg)* `--server.port` | `server.port` | `9999` | HTTP/SSE port (`PILOT_PORT` is used by `scripts/pilot-cli.mjs`) |
| `PILOT_PROFILE` | `spring.profiles.active` | `local` | Active Spring profile |
| `PILOT_DATA_DIR` | `pilot.data.dir` | `${user.dir}/.pilot` | Root directory for SQLite DB, snapshots, attachments, browser assets, and traces |
| `PILOT_ATTACHMENTS_DIR` | `pilot.attachments.dir` | `<dataDir>/attachments` | Custom attachment storage directory |
| `PILOT_DESKTOP_LAUNCH` | `pilot.desktop.launch` | `true` | Auto-open Electron desktop window on server start |
| `PILOT_DESKTOP_PROVISION` | `pilot.desktop.provision` | `true` | Auto-install `pilot-desktop` npm dependencies when missing |
| `PILOT_RUNTIME_PROVISION` | `pilot.runtime.provision` | `true` | Auto-provision private Python 3.12 / Node 22 into `.pilot/runtime` for `run_command` |
| `PILOT_RUNTIME_LAZY` | `pilot.runtime.lazy` | `true` | Defer private runtime download until first need to keep startup fast |
| `PILOT_START_CHECK_ONLY` | *(launcher only)* | `false` | Run environment prep and build checks in `start.sh` / `start.cmd` without starting the server |
| `PILOT_OFFLINE` | *(launcher only)* | `false` | Force offline mode in launcher scripts |

### Model Providers & Timeouts

| Variable | YAML Property | Default | Description |
| --- | --- | --- | --- |
| `PILOT_MODEL_API_KEY` | `pilot.model.api-key` | Empty | Provider API key (leave empty for Mock mode or keyless Ollama/LM Studio/vLLM) |
| `PILOT_MODEL_ENDPOINT` | `pilot.model.endpoint` | `https://api.openai.com/v1/chat/completions` | Base URL or full endpoint for OpenAI Chat Completions, OpenAI Responses, Anthropic Messages, Gemini, or any of the 12 `ModelAdapter` providers (DeepSeek, Zhipu/Z.ai GLM + Coding Plan, Qwen, Kimi, OpenRouter, Groq, Mistral, MiniMax, xAI Grok) |
| `PILOT_MODEL_MODEL` | `pilot.model.model` | `gpt-4o-mini` | Default model identifier |
| `PILOT_MODEL_PROTOCOL` | `pilot.model.protocol` | Auto-detected | Optional explicit wire protocol override |
| `PILOT_MODEL_TIMEOUT_SECONDS` | `pilot.model.timeout-seconds` | `900` | Per-request total timeout in seconds (headers + full body; overridable per model in UI) |
| `PILOT_MODEL_IDLE_TIMEOUT_SECONDS` | `pilot.model.idle-timeout-seconds` | `150` | Stream idle timeout in seconds (`0` follows total timeout) |
| `PILOT_MODEL_CONNECT_TIMEOUT_SECONDS` | `pilot.model.connect-timeout-seconds` | `10` | TCP/TLS connect timeout shared by chat and model listing |
| `PILOT_VOICE_MODEL` | *(voice)* | Empty | Default transcription model for OpenAI-compatible / local Whisper endpoints |
| `PILOT_VOICE_MAX_RECORDING_SECONDS` | *(voice)* | `120` | Maximum voice recording duration in seconds |

**Built-in Response Size Caps**: 32 MiB JSON body, 64 MiB cumulative SSE stream, 1,048,576 characters per SSE line, 64 KiB error response body, 4 MiB model list/search payload, and 2 MiB `web_fetch` body.

### Agent Loop, Workflow & Budgets

| Variable | YAML Property | Default | Description |
| --- | --- | --- | --- |
| `PILOT_WORKSPACE` | `pilot.agent.workspace` | `${user.dir}` | Default workspace root accessible to file/shell tools |
| `PILOT_PERMISSION_MODE` | `pilot.agent.permission-mode` | `AUTO` | Tool approval tier: `READ_ONLY`, `ASK`, `AUTO_EDIT`, or `AUTO` |
| `PILOT_AGENT_GOAL_MODE_ENABLED` | `pilot.agent.goal-mode-enabled` | `true` | Enable `/goal` autonomous task orchestration |
| `PILOT_AGENT_COMPLETION_CHECKS` | `pilot.agent.completion-checks` | `false` | Opt into strict completion checks (verification nudges before a coding turn finishes) |
| `PILOT_AGENT_ADVERSARIAL_REVIEW_ENABLED` | `pilot.agent.adversarial-review-enabled` | `false` | Opt into an extra adversarial review after complex diagnostic or architecture answers |
| `PILOT_AGENT_LINT_GATE_ENABLED` | `pilot.agent.lint-gate-enabled` | `false` | Run repository lint gate at completion |
| `PILOT_AGENT_LINT_ON_FAILURE` | `pilot.agent.lint-on-failure` | `retry` | Policy on lint failure: `retry`, `pass`, or `stop` |
| `PILOT_AGENT_REPOSITORY_BRIEF` | `pilot.agent.repository-brief` | `full` *(in `application.yaml`)* | Initial repo snapshot level: `full`, `brief`, or `off` |
| `PILOT_AGENT_MAX_STEPS` | `pilot.agent.max-steps` | `1000` | Circuit-breaker step ceiling per run segment |
| `PILOT_AGENT_DIRECT_MAX_REQUESTS` | `pilot.agent.direct-max-requests` | `500` | Model request convergence ceiling per normal turn segment |
| `PILOT_AGENT_CONTEXT_MAX_CHARS` | `pilot.agent.context-max-chars` | `400000` | Character-estimated context budget (`20000`–`2000000`) |
| `PILOT_AGENT_REPEAT_REMIND_AT` | `pilot.agent.repeat-remind-at` | `3` | Consecutive identical no-progress tool calls before reminder (`0` disables; must be `< repeat-abort-at`, default `5`) |
| `PILOT_AGENT_APPROVAL_TIMEOUT_SECONDS` | `pilot.agent.approval-timeout-seconds` | `300` | Seconds before an unanswered approval request times out as rejected |
| `PILOT_AGENT_RUN_THREADS` | `pilot.agent.run-threads` | `4` | Concurrent run execution threads (`1`–`16`) |
| `PILOT_AGENT_DIRECT_MAX_INPUT_TOKENS` / `_OUTPUT_TOKENS` / `_ACTIVE_MILLIS` | `pilot.agent.direct-max-*` | `50M` / `2M` / `8h` | High-water accident circuit breakers for standard runs |
| `PILOT_AGENT_GOAL_MAX_INPUT_TOKENS` / `_OUTPUT_TOKENS` / `_ACTIVE_MILLIS` | `pilot.agent.goal-max-*` | `50M` / `2M` / `8h` | High-water accident circuit breakers for `/goal` runs |
| `PILOT_WORKFLOW_ENABLED` | `pilot.workflow.enabled` | `true` | Enable the structured coding workflow (plan approval and guardrails) |
| `PILOT_WORKFLOW_PLAN_APPROVAL_BEFORE_EDIT` | `pilot.workflow.plan-approval-before-edit` | `false` | Require explicit plan approval before every code edit |

Verification is model-driven: the agent runs the project's checks through ordinary tools and records real results. The runtime does not execute hidden test commands or overwrite the model's final answer on its own.

### Execution Sandbox & Containers

| Variable | YAML Property | Default | Description |
| --- | --- | --- | --- |
| `PILOT_EXECUTION_ISOLATION` | `pilot.execution.isolation` | `local` | Verification command isolation: `local` (OS sandbox) or `container` (Docker/Podman; fails visible if unavailable) |
| `PILOT_CONTAINER_RUNTIME` | `pilot.execution.runtime` | Auto-detected | Explicit container runtime binary (`docker` or `podman`) |
| `PILOT_EXECUTION_NETWORK` | `pilot.execution.network` | `false` | Allow outbound network inside container verification builds |
| `PILOT_EXECUTION_COMMAND_NETWORK` | `pilot.execution.command-network` | `true` | Allow outbound network inside macOS Seatbelt / Linux bubblewrap `run_command` sandbox |
| `PILOT_WINDOWS_SANDBOX_RUNNER` | *(sandbox)* | `<dataDir>/bin/pilot-sandbox.exe` | Override path to Windows restricted-token sandbox runner |
| `PILOT_SANDBOX_ENABLED` / `PILOT_SANDBOX_STRICT` | *(sandbox)* | `true` / `false` | Toggle OS sandbox or enforce strict fail-closed probing |

### Browser Automation & Ego Lite

| Variable | YAML Property | Default | Description |
| --- | --- | --- | --- |
| `PILOT_BROWSER_LAZY` | `pilot.browser.lazy` | `true` | Defer Chromium download/launch until first browser panel open or `/browser` turn |
| `PILOT_BROWSER_HEADLESS` | `pilot.browser.headless` | `true` | Run built-in Chromium headlessly inside the Browser panel (`false` opens OS window when GUI exists) |
| `PILOT_BROWSER_ALLOW_HOSTS` | `pilot.browser.allow-hosts` | Empty | Comma/whitespace-separated host allowlist (`*.example.com` matches subdomains). Required for external CDP targets |
| `PILOT_BROWSER_DENY_HOSTS` | `pilot.browser.deny-hosts` | Empty | Host denylist (always wins over `allow-hosts`) |
| `PILOT_BROWSER_SENSITIVE_HOSTS` | `pilot.browser.sensitive-hosts` | Empty | Additional auth/sensitive domains subject to DOM/frame masking |
| `PILOT_BROWSER_SENSITIVE_ALLOW_HOSTS` | `pilot.browser.sensitive-allow-hosts` | Empty | Exceptions to sensitive-host auth masking (never overrides hard-blocked payment pages) |
| `PILOT_BROWSER_MAX_DOWNLOAD_BYTES` | `pilot.browser.max-download-bytes` | `0` (`50 MiB`) | Single-file browser download cap in bytes (`0` uses 50 MiB default) |
| `PILOT_BROWSER_CDP` | `pilot.browser.cdp-endpoint` | Empty | Loopback Chrome/Edge CDP debug URL (e.g., `http://127.0.0.1:9222`) |
| `PILOT_BROWSER_PERSISTENT_PROFILE` | `pilot.browser.persistent-profile` | `false` | Persist built-in Chromium login profile across restarts |
| `PILOT_BROWSER_HOME` | `pilot.browser.home` | `<dataDir>/browser` | Override Playwright sidecar & bundled browser storage directory |
| `PILOT_BROWSER_PREFER_BUNDLED` | `pilot.browser.prefer-bundled` | `true` | Prefer Pilot-managed Chromium over system Chrome/Edge |
| `PILOT_EGO_BIN` | `-Dpilot.browser.ego-bin` | Auto-discovered | Explicit path to local `ego-browser` executable for Ego Lite integration |

### Web Search, Skills, Security, Mobile & Retention

| Variable | YAML Property | Default | Description |
| --- | --- | --- | --- |
| `PILOT_WEB_SEARCH_PROVIDER` | `pilot.web-search.provider` | `auto` | `auto`, `bocha`, `tavily`, `brave`, `serper`, `exa`, `searxng`, or `public` |
| `PILOT_WEB_SEARCH_API_KEY` | `pilot.web-search.api-key` | Empty | Generic search API key (or per-provider `PILOT_WEB_SEARCH_{BOCHA,TAVILY,BRAVE,SERPER,EXA}_API_KEY`) |
| `PILOT_WEB_SEARCH_FALLBACK_ENABLED` | `pilot.web-search.fallback-enabled` | `true` | Fall back to local SearXNG and public read-only APIs on primary failure |
| `PILOT_WEB_SEARCH_PROXY` | `pilot.web-search.proxy` | Empty | Outbound HTTP(S) proxy for cloud search and managed SearXNG (loopback stays direct) |
| `PILOT_WEB_SEARCH_LOCAL` / `_LAZY` | `pilot.web-search.local` / `.lazy` | `true` / `true` | Manage local SearXNG instance and defer startup until first search |
| `PILOT_SKILLS_DIR` | `pilot.skills.user-dir` | `<dataDir>/skills` | User-level personal skills directory |
| `PILOT_SKILLS_DISCOVER_USER_COMPAT` | `pilot.skills.discover-user-compat` | `true` | Also scan `~/.agents/skills`, `~/.agent/skills`, `~/.claude/skills`, and `~/.cursor/skills` |
| `PILOT_SECURITY_MODE` | `pilot.security.mode` | `local` | `local` (loopback only) or `token` (shared bearer token required) |
| `PILOT_SECURITY_TOKEN` | `pilot.security.token` | Empty | Shared access token when `mode=token` |
| `PILOT_SECURITY_ALLOWED_ORIGINS` | `pilot.security.allowed-origins` | Empty | Explicit CORS/origin allowlist for remote reverse proxies |
| `PILOT_SECURITY_ALLOWED_HOSTS` | `pilot.security.allowed-hosts` | Loopback only | Explicit `Host` header allowlist (with port) for custom proxy domains |
| `PILOT_SECURITY_RATE_LIMIT` | `pilot.security.rate-limit-per-minute` | `600` | Per-minute API rate limit |
| `PILOT_SECURITY_AUDIT` | `pilot.security.audit` | `true` | Write access audit logs to `.pilot/audit/` |
| `PILOT_MOBILE_MODE` | `pilot.mobile.mode` | `auto` | `auto` (P2P direct + public iroh relay fallback) or `direct` (disable public discovery/relay) |
| `PILOT_MOBILE_RELAY` | `pilot.mobile.relay` | Empty | Custom iroh relay URL (e.g., `https://relay.example.com:443`) |
| `PILOT_RETENTION_DAYS` | `pilot.retention.days` | `0` (keep all) | Daily purge threshold for aged events, snapshots, and traces (sessions remain) |
| `PILOT_RETENTION_SNAPSHOTS_MAX_MB` | `pilot.retention.snapshots-max-mb` | `1024` | Disk budget for `.pilot/snapshots` (oldest completed runs reclaimed first; `0` disables) |
| `PILOT_RETENTION_BACKUPS_DAYS` / `_VALIDATION_DAYS` / `_ATTACHMENTS_DAYS` | `pilot.retention.*-days` | `0` | Separate retention windows for backups, validation evidence, and orphaned attachments |
| `PILOT_DEBUG_DUMP_MODEL_REQUESTS` | `pilot.debug.dump-model-requests` | `false` | Dump redacted model request payloads to `.pilot/debug-requests/` (`0600` on POSIX) |

---

## 3. Data Directory (`.pilot/`) Anatomy

By default, Pilot stores all runtime state under `${user.dir}/.pilot` (git-ignored). Setting `PILOT_DATA_DIR` relocates this tree cleanly.

```text
.pilot/
├── pilot.db                  # SQLite event store, sessions, projects, settings (WAL mode, 0600 on POSIX)
├── pilot.db-wal / -shm       # SQLite WAL journal & shared-memory files
├── attachments/              # Uploaded message attachments (bounded by AttachmentLimits)
├── audit/                    # Security access audit logs
├── backups/                  # Verified backup archives created via UI or maintenance CLI
├── browser/                  # Managed Playwright sidecar, Chromium binaries, persistent profile
├── browser-evidence/         # Screenshots, DOM captures, and .replay.json recordings
├── commands/                 # Background command task metadata & logs
├── debug-requests/           # Redacted model request dumps (only when dump-model-requests=true)
├── mobile/                   # Host cryptographic identity & authorized Android device records
├── repository-briefs/        # Cached workspace brief snapshots keyed by repo fingerprint
├── runtime/                  # Provisioned private Python / Node toolchains (when enabled)
├── searxng/                  # Local managed SearXNG runtime (when lazy-started)
├── skills/                   # User-level personal skills (overridable via PILOT_SKILLS_DIR)
├── skills-prefs.json         # Pinned, unpinned, and disabled skill preferences
├── snapshots/                # Pre-write file snapshots powering time-travel checkpoints
├── tasks/                    # Task control contracts & acceptance criteria state
├── tmp/                      # Scoped temporary directory
├── traces/                   # Per-session JSONL execution traces
├── validation/               # ValidationLedger evidence records
├── work-products/            # Generated deliverables (reports, Office files, bundles)
├── workflows/                # Saved workflow & pipeline definitions
└── worktrees/                # Isolated Git worktree checkouts for multi-agent runs
```

> **Tip**: Workspace-level allow rules (such as approved site-scoped browser `evaluate` permissions) are stored in `~/.pilot/workspace-allow.json`, while `.pilot-maintenance/` beside the data directory holds cross-process backup/restore locks and rollback journals.

---

## 4. Attachment & Multipart Limits

- **Message attachments** (`pilot.attachments.*`): Default **32 MiB** per file and **64 MiB** total per message (managed by `AttachmentLimits`). Mobile clients derive stricter caps automatically (**16 files max**, **2 MiB/file**, **6 MiB total**).
- **Voice multipart uploads** (`spring.servlet.multipart.*`): Default `max-file-size: 10MB`, `max-request-size: 11MB`.

---

## Related Documentation

- [Getting Started](getting-started.md) — First launch and model quick setup
- [Deployment & Operations](deployment-and-operations.md) — Production self-hosting, CLI daemon, backups, and offline restore
- [Security & Privacy](security.md) — Security implications of `AUTO`, sandboxes, browser allowlists, and `token` mode
- [Skills, Rules & Slash Commands](skills-and-rules.md) — Skill directories and `PILOT_SKILLS_DISCOVER_USER_COMPAT`
- [Browser Automation & Ego Lite](browser-automation.md) — Browser engine modes, CDP, and `PILOT_EGO_BIN`
