# Troubleshooting & FAQ

[English](troubleshooting.md) | [简体中文](zh-CN/troubleshooting.md)

> Last updated: 2026-12-15

Use this playbook to diagnose common Pilot issues across startup, models, permissions/sandboxes, browsers (Playwright/CDP/Ego Lite), mobile pairing, and local storage.

---

## 1. Quick Diagnostic Checklist

Before digging into logs, collect baseline facts in 30 seconds:

1. Check server health and sandbox reporting:
   - **macOS / Linux**: `curl -s http://127.0.0.1:9999/api/health`
   - **Windows PowerShell**: `Invoke-RestMethod http://127.0.0.1:9999/api/health`
2. Open **Settings → Diagnostics** to verify runtime mode (`classes` vs. `jar`), `dataDir`, `tempDir`, and `sandbox.available` / `sandbox.enforcement`.
3. Export a redacted diagnostic bundle (`sanitized=true`) via **Settings → Diagnostics → Export Diagnostics** (`GET /api/diagnostics/export?sessionId=...`) before filing an issue.
4. Inspect the latest failed run locally via the read-only diagnostic CLI: `node scripts/run-diagnostics.mjs --latest-failed` (or pass a specific ID: `node scripts/run-diagnostics.mjs <runId|sessionId> [--json]`).

---

## 2. Startup, Ports & Runtime Provisioning

### Port `9999` is already in use
Launch on an alternate port:
- macOS / Linux: `bash start.sh --server.port=10001`
- Windows PowerShell: `.\start.cmd --server.port=10001`

### `start.sh` fails on Windows Git Bash
`start.sh` explicitly rejects Windows Git Bash to avoid POSIX/Win32 path translation errors. Run `.\start.cmd` from PowerShell or Command Prompt instead.

### `sqlite-jdbc` native access error on Java 25
When running `pilot-server-*.jar` directly with `java`, Java 25 requires explicit native-access permission:
```sh
java --enable-native-access=ALL-UNNAMED -jar pilot-server/target/pilot-server-*.jar
```

### Automatic Linux Java/Node provisioning fails on Alpine / musl
Automatic Linux provisioning targets **glibc** distributions. On musl systems, install Java 25 and Node 22 manually and point `JAVA_HOME` / `PATH` accordingly (see [SOURCE_ENVIRONMENT.md](../SOURCE_ENVIRONMENT.md)).

### Electron desktop window does not open
- Check whether `PILOT_DESKTOP_LAUNCH=false` is set.
- You can always access the identical workbench in a browser at <http://localhost:9999>.
- Re-install desktop dependencies with `npm --prefix pilot-desktop ci` and run `npm --prefix pilot-desktop test`.

---

## 3. Model Endpoints, Timeouts & Failover

### Responses are simulated ("Mock mode")
No `PILOT_MODEL_API_KEY` was configured and no live model preset is selected. Configure a cloud API key or a keyless local server (Ollama, LM Studio, llama.cpp, vLLM) under **Settings → Model**.

### Requests time out on long reasoning turns
- Default total timeout is `900s` (`PILOT_MODEL_TIMEOUT_SECONDS`) and stream idle timeout is `150s` (`PILOT_MODEL_IDLE_TIMEOUT_SECONDS`; set `0` to follow total timeout).
- Override timeouts per endpoint/model in **Settings → Model** without restarting Pilot.

### Automatic failover did not trigger
Backup failover activates on exhausted HTTP `429`/`401`/`402`/`403` or transport disconnects. By design, Pilot does **not** fail over on `400` bad request, context-window overflow, or explicit user cancellation.

### Inspecting raw outbound model requests (safely)
Set `PILOT_DEBUG_DUMP_MODEL_REQUESTS=true` to write `SecretScrubber`-redacted request payloads to `.pilot/debug-requests/` (`0600` on POSIX). Disable it after troubleshooting to avoid extra disk writes.

---

## 4. Permissions, OS Sandboxes & Windows ACLs

### Command rejected with exit code `127` and `pilot-sandbox:` error (Windows)
Pilot's Windows sandbox is **fail-closed**: it refuses to run commands unsandboxed when `pilot-sandbox.exe` is missing, smoke-probing fails, or ACL authorization fails.
1. Inspect `sandbox.detail` and `sandbox.repairHint` in `GET /api/health` or **Settings → Diagnostics**.
2. Verify `pilot-sandbox.exe` exists at `<dataDir>/bin/pilot-sandbox.exe` (or build it via `.\scripts\build-windows-sandbox.ps1`).
3. Confirm `pilot-sandbox.exe` is **not** inside a Low-integrity folder (which causes `SetNamedSecurityInfo` error `5`).
4. Run the non-destructive ACL repair script:
   ```powershell
   .\scripts\repair-windows-sandbox-acl.ps1 -Path "C:\work\my-repo" -AllowRoot "C:\work\my-repo"
   ```
5. Check `.pilot/acl-repair/acl-report.jsonl`. If `nextAction=stop`, an explicit `DENY` ACE or foreign directory owner must be resolved manually; rollback anytime with `.pilot/acl-repair/acl-restore.ps1`.

### A legitimate command is blocked by `CommandRiskGuard`
Hard redlines (deleting `/`, home directory, workspace root, or out-of-workspace targets) are non-bypassable even under `AUTO`. Scope the command strictly inside the active workspace or run the administrative action manually outside Pilot.

### Sandboxed command cannot download dependencies
- Under `WORKSPACE_WRITE`, macOS/Linux command network access is enabled by default (`PILOT_EXECUTION_COMMAND_NETWORK=true`). If you set it to `false`, re-enable it or pre-populate caches.
- Under `PILOT_EXECUTION_ISOLATION=container`, outbound network defaults to `false` (`PILOT_EXECUTION_NETWORK=false`); enable it explicitly only when refreshing dependency caches.
- If a session is temporarily in `READ_ONLY` sandbox mode, check **Settings → Command Sandbox → Current Session** (`GET /api/sessions/{id}/sandbox-mode`).

---

## 5. Browser, CDP & Ego Lite

### Built-in browser takes time on first `/browser` turn
`PILOT_BROWSER_LAZY=true` defers Playwright Chromium installation until first use. Subsequent turns reuse `.pilot/browser/browsers`. You can trigger pre-warming via `POST /api/settings/browser/prepare`.

### External Chrome CDP refuses to open or interact with a site
- `PILOT_BROWSER_CDP` only accepts loopback endpoints (e.g., `http://127.0.0.1:9222`).
- External CDP sessions enforce a strict host allowlist: an empty `allow-hosts` list means **no hosts are accessible**. Add target hosts in **Settings → Browser** or `PILOT_BROWSER_ALLOW_HOSTS`.

### `/ego-browser` reports `ego-browser` not detected or onboarding incomplete
1. Verify Ego Lite is installed locally and complete its first-time onboarding in the Ego Lite app.
2. If installed in a non-standard path, set `PILOT_EGO_BIN=/path/to/ego-browser` (or `-Dpilot.browser.ego-bin=...`).
3. Probe readiness via `POST /api/settings/browser/probe-ego`.
4. To fall back immediately to Pilot's built-in Chromium, use `/browser` instead of `/ego-browser`.

### Agent stops on login, MFA, CAPTCHA, or payment page
This is intentional security behavior. Payment automation is hard-blocked and login/CAPTCHA gates trigger a human `handoff`. Complete the step yourself in the Browser panel or Ego Lite window, then click **Resume**.

---

## 6. Mobile Pairing & Connectivity

### Windows x64: "Native mobile connection library failed to load"
`iroh_ffi.dll` depends on `VCRUNTIME140.dll`. Install or repair the official **Microsoft Visual C++ x64 Redistributable**, ensure the temp directory is writable, and check whether endpoint security software quarantined the DLL. Never download standalone DLLs from third-party sites.

### Intel macOS or Windows ARM64 bridge refuses to start
Upstream `iroh` 1.1.0 does not publish native FFI binaries for Intel macOS or Windows ARM64; Pilot rejects bridge startup explicitly on those architectures rather than crashing ambiguously.

### Mobile pairing QR code does not appear in a source checkout
Source launches (`start.sh` / `start.cmd`) do not automatically build the optional Java 21 mobile bridge. Install Java 21 and run:
```sh
node scripts/mobile.mjs build-bridge
```
Then restart the Pilot server.

### Mobile approval shows "Reconcile submission status" after signal drop
Pilot never blindly replays unconfirmed write/approval mutations after a disconnect. Tap **Reconcile** to query the host's idempotent receipt and confirm whether the action already executed.

---

## 7. Storage, Backups, Recovery & Skills

### Server startup reports an incomplete previous restore
Run offline rollback after stopping the server:
```sh
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar maintenance rollback --data-dir=/path/to/.pilot
```

### A custom skill is missing from `/` autocomplete
1. Open **Settings → Skills** and check the invalid skills section (`SkillCatalog.invalid()`).
2. Confirm `SKILL.md` has a valid `description`, stays under **2,000 lines / 128 KB**, and only declares contracts supported by `GET /api/maintenance/contracts`.
3. Check whether a higher-precedence scope (`PROJECT > USER > BUILTIN`) or reserved system slash command shadowed the trigger name.
4. For external skills (`~/.agents/skills`, `~/.claude/skills`, `~/.cursor/skills`), confirm `PILOT_SKILLS_DISCOVER_USER_COMPAT` is not set to `false`.

---

## Related Documentation

- [Configuration Reference](configuration.md) — Verify exact environment variable names and defaults
- [Windows Command Sandbox](windows-sandbox.md) — Detailed ACL repair and rollback steps
- [Browser Automation & Ego Lite](browser-automation.md) — Engine modes, CDP allowlists, and Ego Lite probe behavior
- [Deployment & Operations](deployment-and-operations.md) — Offline maintenance CLI and upgrade checklist
- [Reliability: Persistence, Restart & Soak](reliability.md) — Expected behavior after `SIGKILL` crashes
