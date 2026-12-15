# Security & Privacy

[English](security.md) | [简体中文](zh-CN/security.md)

> Last updated: 2026-12-15

Pilot reads your chosen workspace, sends prompts and relevant snippets to your configured model endpoint, and can modify files, run shell commands, and control a browser locally. It is designed for **supervised local engineering and verification**—not as a multi-tenant VM sandbox, backup replacement, or public multi-user SaaS.

---

## 1. Recommended First-Run Habits

1. Start in a disposable Git repository with an isolated data directory (`PILOT_DATA_DIR`).
2. Switch permission mode from `AUTO` to **`ASK`** or **`READ_ONLY`** (or press `Shift+Tab` for read-only `plan` mode) before your first live run.
3. Inspect target paths, inline diff previews, and exact command strings on every approval card; reject with a reason whenever uncertain.
4. Keep API keys in environment variables or git-ignored `application-local.yaml`—never inside workspace files.
5. Verify your workspace does not contain secrets or regulated data that must not leave your machine before calling external model APIs.

---

## 2. Tool Permissions & Local Execution

### Permission Modes

| Mode | Behavior |
| --- | --- |
| `AUTO` *(default)* | Aligned with Full Access execution ergonomics: routine workspace edits, file writes, and ordinary commands (including routine `git push` and tool calls) run automatically, **while `CommandRiskGuard` hard redlines remain non-bypassably blocked** and active OS sandbox boundaries still apply. |
| `AUTO_EDIT` | Workspace file edits and loopback browser interactions run automatically; shell commands and external high-risk actions require explicit approval. |
| `ASK` | Read-only tools run automatically; file writes, interactive browser actions, and shell commands require per-action approval. |
| `READ_ONLY` | Only read-only tools execute; writes, interactive browser actions, and commands are rejected. *(Already-trusted MCP servers may still launch; see [MCP Trust Model](design-mcp-trust.md).)* |

Message-level **`plan` mode**, **`/review`**, and **`/grill-me`** strip write and side-effect tools (including deferred tools) at tool-assembly time and enforce a `READ_ONLY` permission gate.

### Command Redlines (`CommandRiskGuard`)
Even under `AUTO` or broad workspace allow rules, `CommandRiskGuard`:
- **Hard-blocks (non-bypassable)** deleting `/`, user home directories, system drives, the workspace root, or paths outside the workspace—including when wrapped inside nested shells (`sh -c`, `bash -c`, `cmd /c`, `powershell -Command`).
- **Gates high-risk actions under interactive modes (`AUTO_EDIT` / `ASK`)** such as force-pushing or deleting protected branches (`main`, `master`, `dev`, `develop`, `prod`, `release/*`) and commands suspected of credential exfiltration (`.env`, `.ssh`, private keys, or secret environment variables in single commands or pipelines).

### OS-Level Command Sandbox (`OsSandbox`)
Main-session `run_command` executes inside a platform sandbox governed by three selectable **Sandbox Modes** configurable at **Global → Project → Session** precedence (`SESSION > PROJECT > GLOBAL`):

| Sandbox Mode | Behavior |
| --- | --- |
| `READ_ONLY` | Commands can read files; workspace and build caches are read-only; only private temp dir is writable. |
| `WORKSPACE_WRITE` *(default)* | Workspace, linked project folders, build caches, and private temp dir are writable; all other filesystem writes are denied. |
| `FULL_ACCESS` | Explicitly disables OS sandboxing and runs directly on the host (clearly labeled in tool output). |

Platform implementations:
- **macOS (Seatbelt)** & **Linux (bubblewrap)**: Default-deny writes outside workspace/linked directories/build caches, with explicit PTY device allowlisting (`d4e844a2`) so interactive terminal commands work cleanly inside the sandbox; `.git/config`, `.git/hooks`, and `.git/info` are locked read-only; optional network block via `PILOT_EXECUTION_COMMAND_NETWORK=false`.
- **Windows (Restricted Token + Low Integrity)**: Fail-closed restricted-token runner (`pilot-sandbox.exe`) restricting writes (`enforcement: "partial"`). If the runner is missing, probing fails, or ACL authorization fails, the command **does not execute** (exit code `127`) rather than silently falling back to unsandboxed host execution. See [Windows Command Sandbox](windows-sandbox.md).
- **Optional Container Isolation**: Set `PILOT_EXECUTION_ISOLATION=container` to run verification commands inside Docker/Podman containers (`PILOT_EXECUTION_NETWORK=false` by default). If no container runtime is available, Pilot refuses silent fallback and reports the reason on `/api/maintenance/status`.

### Path & Checkpoint Boundaries
- `PathValidator` resolves the deepest existing ancestor using `NOFOLLOW_LINKS` + `toRealPath()` to defeat symlink escapes and dangling links.
- Checkpoints (backed by Shadow Git crash-safe snapshots) protect writes made through Pilot's file tools (`edit_file`, `write_file`, `create_file`, `delete_file`, `move_file`, `apply_patch`). Side effects from shell commands or external processes cannot be automatically rolled back—always maintain Git commits and independent backups.

---

## 3. Browser Privacy & Security Boundaries

- **Origin & Port Isolation**: Built-in Playwright Chromium defaults to loopback addresses with per-port isolation across `localhost`, `127.0.0.1`, and `[::1]`, blocking cross-port and unauthorized cross-origin redirects while logging `blockedOrigins`.
- **Host Policies**: External hosts obey `PILOT_BROWSER_ALLOW_HOSTS` and `PILOT_BROWSER_DENY_HOSTS` (`deny` always wins). External Chrome CDP (`cdp`) never touches any host unless explicitly listed in `allow-hosts`.
- **Ego Lite (`ego` / `/ego-browser`) Guardrails**: Passes structured JSON payloads over stdin (zero shell interpolation), applies the same `allow-hosts`/`deny-hosts` policies, hard-blocks destructive CDP methods (`Network.clearBrowserCookies`, `Network.clearBrowserCache`, `Browser.close`, `Browser.crash`, `Browser.crashGpuProcess`), and enforces sensitive-page human handoff.
- **Sensitive Page Masking & Payment Hard Blocks**: Login/MFA and payment/checkout pages suppress DOM text and element metadata from the model and redact/skip frames in screenshots and `.replay.json` recordings. Automated interaction on payment/checkout pages is hard-blocked at the tool layer and routed to user `handoff`.
- **Subagent Isolation & Take Control**: `browser_agent` exposes only browser actions with `evaluate`, filesystem, and shell access removed. Clicking **Stop / Take Control** preempts automation in milliseconds and locks control until explicitly resumed.
- **In-Page `evaluate` Approval**: Always requires approval; optional site-scoped allow rules (`browser(evaluate:https://host)` in `~/.pilot/workspace-allow.json`) are action-scoped, revocable in Settings, and never unlock uploads, downloads, or sensitive pages.
- **Upload & Download Inspection**: Uploads are limited to workspace allowlists (≤ 10 files, ≤ 25 MiB/file, ≤ 50 MiB total) and highlight sensitive filenames (`.env`, private keys). Downloads undergo two-stage inspection against 39 dangerous extensions, dangerous MIME types, executable magic bytes (`MZ`, `ELF`, `Mach-O`, `#!`, `.lnk`), and size caps (`PILOT_BROWSER_MAX_DOWNLOAD_BYTES`, default 50 MiB), cancelling and deleting blocked files.

---

## 4. Desktop & Mobile Client Boundaries

- **Electron Desktop (`pilot-desktop`)**: All IPC channels pass through `workbench-security.mjs`, verifying sender window, main frame, and exact Chromium origin simultaneously. Subframes and external/offline pages never receive `pilotDesktop`. Cross-origin links open in a separate browser view without replacing the workbench.
- **Android Mobile (`pilot-mobile`)**: Uses encrypted QUIC via iroh 1.1.0 with single-use 5-minute pairing codes and device-scoped Android Keystore encryption. The mobile route allowlist never exposes settings modification, pairing administration, arbitrary proxies, or model API keys.

---

## 5. Model Endpoints, Redaction & Retention

- **External Model Data Flow**: Live runs send prompts, relevant workspace excerpts, and tool outputs to your configured model endpoint. Running Pilot locally does **not** make cloud API calls local. For strictly offline operation, connect a local model server (Ollama, LM Studio, llama.cpp, vLLM).
- **Unified Redaction (`SecretScrubber`) & SSRF Protection**: Masks Bearer/Basic headers, common key prefixes (`sk-`, `ghp_`, `AKIA`, `AIza`, `xox`, `glpat`, `hf_`), PEM private keys, and embedded URL credentials across model errors, search errors, command outputs, desktop logs, request dumps, and diagnostic bundles (`sanitized=true`). Settings APIs never return plaintext secrets. `web_fetch` re-validates every redirect hop (max 5) against loopback, RFC1918 private, link-local, CGNAT, and IPv6 ULA ranges.
- **POSIX File Permissions & Retention**: On POSIX systems, `.pilot/pilot.db` and `.pilot/debug-requests/` default to `0600`. Data is retained indefinitely by default; positive `PILOT_RETENTION_DAYS` purges aged events, snapshots, and traces daily (not cryptographic erasure; sessions themselves remain), and `PILOT_RETENTION_SNAPSHOTS_MAX_MB` (default `1024`) caps snapshot disk usage.

---

## 6. Remote Access

Default `PILOT_SECURITY_MODE=local` binds strictly to `127.0.0.1`. Switching to `PILOT_SECURITY_MODE=token` authorizes any client presenting `PILOT_SECURITY_TOKEN`—there is **no** per-user, role, or per-session isolation.

Never expose Pilot directly to the public internet. When remote access is required:
1. Place Pilot behind TLS and a maintained authenticating reverse proxy.
2. Configure exact `PILOT_SECURITY_ALLOWED_ORIGINS`, `PILOT_SECURITY_ALLOWED_HOSTS`, and `PILOT_SECURITY_RATE_LIMIT`.
3. Keep `PILOT_SECURITY_AUDIT=true` and guard proxy access logs (browser `EventSource` SSE clients may transmit tokens via `?token=` query parameters when custom headers are unavailable).

---

## 7. Reporting Vulnerabilities

Follow [SECURITY.md](../SECURITY.md) for private vulnerability disclosure. Never post API keys, access tokens, personal data, or unredacted logs in public issues or screenshots.

---

## Related Documentation

- [MCP Trust Model](design-mcp-trust.md) — Cryptographic startup config & tool definition pinning
- [Windows Command Sandbox](windows-sandbox.md) — Windows restricted-token sandbox & ACL repair
- [Browser Automation & Ego Lite](browser-automation.md) — Browser isolation, Ego Lite bridge, and privacy controls
- [Scope & Boundaries](scope.md) — Explicit non-guarantees and non-coverage
- [Configuration Reference](configuration.md) — All security, sandbox, and retention variables
