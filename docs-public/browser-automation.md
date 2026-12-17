# Browser Automation & Ego Lite

[English](browser-automation.md) | [简体中文](zh-CN/browser-automation.md)

> Last updated: 2026-12-17

Pilot provides supervised, auditable browser automation for web UI verification, form workflows, and visual debugging. Instead of giving a coding agent unrestricted browser scripts, Pilot runs browser work through an isolated subagent (`browser_agent`), a multi-engine `BrowserRuntime`, live human preemption (**Take Control**), and tamper-evident host-side browser evidence.

---

## 1. Three Browser Engines

Configure your default engine in **Settings → Browser** (`GET/PUT /api/settings/browser`) or switch per turn with slash commands:

| Engine Mode | Backend Class | Best For | Default State |
| --- | --- | --- | --- |
| **`builtin`** *(default)* | `PlaywrightBackend` (managed Chromium in `.pilot/browser/`) | Reproducible headless/GUI testing inside Pilot's right-hand Browser panel with zero external setup | Lazy-provisioned (`PILOT_BROWSER_LAZY=true`) |
| **`cdp`** | `PlaywrightBackend` over loopback Chrome/Edge CDP (`PILOT_BROWSER_CDP`) | Attaching to an existing local Chrome/Edge debugging port (`127.0.0.1:9222`) | Off until configured; strictly requires explicit `allow-hosts` |
| **`ego`** | `EgoBrowserBackend` + `ego-bridge-template.mjs` | Reusing real logged-in browser profiles and human-in-the-loop collaboration via local **Ego Lite (`ego-browser`)** | Zero-dependency off by default; activatable globally or per-turn via `/ego-browser` |

```mermaid
flowchart TB
    User["User Turn (/browser or /ego-browser)"] --> Prep["AgentRunPreparation & BrowserMode.parse"]
    Prep -->|"Normal / /browser"| RT["BrowserRuntime (Active Global Mode)"]
    Prep -->|"/ego-browser or ego-browser skill"| EgoProxy["BrowserRuntime.forEgoSession() (Per-Turn Proxy)"]
    RT -->|"mode=builtin / cdp"| PW["PlaywrightBackend (Bundled Chromium or Loopback CDP)"]
    RT -->|"mode=ego"| Ego["EgoBrowserBackend (stdin JSON -> ego-browser nodejs)"]
    EgoProxy --> Ego
    PW & Ego --> Evidence["BrowserEvidenceService (.replay.json, Screenshots, Origins)"]
```

![Pilot Browser Settings modal showing 3-engine switcher with Ego Lite Bridge active and runtime status badges](images/pilot-browser-ego-desktop.png)
***Settings → Browser** modal showing the 3-engine segmented switcher (`Built-in Stealth` / `Local Chrome (CDP)` / **`Ego Lite Bridge`** active), runtime availability pills, detected `Ego Lite` binary version, persistent profile toggle, and local Chrome CDP scan/launch controls.*

---

## 2. Ego Lite (`/ego-browser`) Integration

Pilot's Ego Lite integration (`EgoBrowserBackend`) bridges cleanly to a locally installed `ego-browser` binary without requiring users to run raw shell commands or loosen command sandboxes:

### Per-Turn Routing Without Mutating Global Settings
- Prefix any prompt with **`/ego-browser [URL or task]`** or activate the built-in **`ego-browser`** skill.
- `BrowserMode.parse` flags `preferEgo` for that turn, and `AgentRunPreparation` routes `browser_agent` through `browserRuntime.forEgoSession()`.
- Your global browser setting (`builtin` or `cdp`) remains untouched for all other sessions and turns.
- In `pilot-web`, `/ego-browser` automatically switches the composer turn into **`act`** mode.

### Bridge Transport, Control Release & Capabilities
- **Executable Discovery**: Resolves `PILOT_EGO_BIN` / `-Dpilot.browser.ego-bin` first, then cross-platform standard install locations. Probe readiness anytime via `POST /api/settings/browser/probe-ego` (read-only `--version` check with 15-second TTL cache—never mutates settings or pops windows).
- **Zero Shell Injection**: Structured JSON payloads are delivered over `stdin` to `ego-browser nodejs` using `ego-bridge-template.mjs`.
- **Turn-End Control Release (`releaseTurnControl()`)**: When a browser turn finishes, `BrowserBackend.releaseTurnControl()` releases active automation ownership while preserving result tabs for the user to inspect or continue interacting with manually.
- **Supported Operations**: Navigation, DOM snapshots/observation, screenshots, click/type/fill, native clipboard `paste`, multi-step `batch`, `task_space` tab handoff/reclaim (`ACTIVE` / `HANDED_OFF` / `RELEASED`), page `fetch`, and guarded `cdp`.
- **Graceful Fallback**: If local `ego-browser` is missing or hasn't completed onboarding, Pilot surfaces the exact probe error and suggests completing Ego Lite onboarding or switching to `/browser` (built-in Chromium).

### Quick Configuration, Probe & Prompt Examples

Configure host policies and optional Ego Lite path in git-ignored `pilot-server/src/main/resources/application-local.yaml` (or via `PILOT_BROWSER_*` / `PILOT_EGO_BIN` environment variables):

```yaml
pilot:
  browser:
    lazy: true
    allow-hosts: docs.example.com,*.github.com
    deny-hosts: payments.example.com
    max-download-bytes: 52428800
```

Verify local Ego Lite readiness (read-only probe, never mutates settings or opens windows):

**macOS / Linux:**

```sh
curl -s -X POST http://127.0.0.1:9999/api/settings/browser/probe-ego
```

**Windows (PowerShell):**

```powershell
Invoke-RestMethod -Method Post http://127.0.0.1:9999/api/settings/browser/probe-ego
```

Compare composer prompts for built-in Chromium vs. per-turn Ego Lite routing:

```text
# Built-in isolated Chromium (ideal for local dev server verification)
/browser Open http://127.0.0.1:5173, verify the login form validation message, and capture a screenshot.

# Per-turn Ego Lite routing (reuses your logged-in profile without changing global browser settings)
/ego-browser Open https://docs.example.com/dashboard, inspect the active alert banner, and pause for handoff if MFA appears.
```

---

## 3. Built-In Playwright Runtime & External CDP

- **Lazy Bundled Chromium**: By default (`PILOT_BROWSER_LAZY=true`, `PILOT_BROWSER_HEADLESS=true`), Chromium is stored under `.pilot/browser/browsers` and provisioned only when you first open the Browser panel or run a `/browser` task. Deleting `.pilot/` cleanly removes all browser binaries.
- **Idle Shutdown**: Headless instances automatically shut down after 10 minutes of inactivity (unless actively viewed in the Browser panel); headed instances (`PILOT_BROWSER_HEADLESS=false`) stay open unless `pilot.browser.idle-shutdown-seconds` is set.
- **Persistent Profiles**: Enable `PILOT_BROWSER_PERSISTENT_PROFILE=true` or manage named site-bound profiles via `/api/browser/profiles` to preserve login state across restarts.
- **Loopback CDP Helpers**: Use **Settings → Browser** (`POST /api/settings/browser/discover-cdp`, `probe-cdp`, `launch-cdp`) to discover or launch a local debuggable Chrome/Edge instance. External CDP strictly refuses non-loopback endpoints and never touches any host outside `allow-hosts`.

---

## 4. Subagent Isolation, Take Control & Interactive Replays

### Isolated `browser_agent` (Engine v2)
- Runs in a dedicated subagent context exposing only browser tools—**zero** filesystem tools, **zero** shell access, and `evaluate` disabled inside the subagent.
- Supports **3-anchor element targeting (v2)**, nested same-origin `iframe` and open Shadow DOM traversal, ARIA tree sensitive-field masking, element occlusion checks, HTML5/coordinate `drag`, visual `(x, y)` fallback, native dialogs, dynamic `filechooser` uploads, multi-tab popup reclaim, `storageState`, network mocks, classic up to 50-step sidecar `batch` runs, and **1–12 step deterministic `BrowserBatchExecutor` verification chains** (`navigate`, `fill_form`, `wait`, `click`, `assert_text`, `console`, `network`, `observe`, `screenshot`) with fail-fast masked traces, viewport screenshot capture, and explicit screenshot path surfacing in `browser_agent` summaries.
- **Host-Side Save Attribution**: Browser observations verify action + active tab + required confirmation text + source revision rather than trusting a bare button click—preventing HTTP 500 save failures from being misreported as completed.
- Multi-agent / sub-channel lanes sync automatically (`childLanes`) so the Browser panel can follow active `browser_agent` lanes cleanly.

### Live Mirror, Take Control & Human Handoff
- During automated control, the Browser panel displays a permanent blue control border and live SSE mirror (`/api/sessions/{id}/browser/stream`).
- Clicking **Stop / Take Control** (`POST /api/sessions/{id}/browser/stop-control`) preempts active `batch`/`wait` steps in milliseconds and locks further automation until you explicitly resume (`POST /api/sessions/{id}/browser/resume`).
- For login screens, MFA, CAPTCHA/anti-bot gates, or payment confirmations, the agent issues a **`handoff`** so you complete the step directly in the Browser panel or Ego Lite window, then click Resume (`POST /api/sessions/{id}/browser/handoff/resume`).

### Zero-Dependency Replays & Diagnostics
- Sessions record `.replay.json` timelines in `.pilot/browser-evidence/` supporting `0.5x / 1x / 2x` playback, step scrubbing, and drag-box coordinate annotations that feed directly back into the composer.
- Additional session endpoints support performance audits (`perf-audit`), Lighthouse checks (`lighthouse`), heap snapshots (`heap-snapshot`), network throttling (`throttle`), TLS certificate inspection (`cert`), and site-data clearing (`clear-site-data`).

---

## 5. Browser Security Guardrails

All browser engines share strict host-side protections:

1. **Origin & Host Policy**: Built-in loopback isolation separates ports across `localhost`, `127.0.0.1`, and `[::1]`. External navigation and `fetch` obey `PILOT_BROWSER_ALLOW_HOSTS` and `PILOT_BROWSER_DENY_HOSTS` (`deny` always wins).
2. **Sensitive Page Masking & Payment Hard Blocks**: Login/MFA and payment/checkout pages suppress DOM text and metadata from the model and redact/skip screenshots and replay frames. Automated clicks/typing/scripts on payment pages are hard-blocked at the tool layer.
3. **Ego Lite CDP Denylist**: `EgoBrowserBackend` unconditionally blocks `Network.clearBrowserCookies`, `Network.clearBrowserCache`, `Browser.close`, `Browser.crash`, and `Browser.crashGpuProcess` so an agent can never wipe your browser profile or crash your browser.
4. **In-Page `evaluate` Approval**: Always requires approval; site-scoped approval saves `browser(evaluate:https://host)` to `~/.pilot/workspace-allow.json` (action-scoped, revocable, never unlocks uploads/downloads/sensitive pages).
5. **Upload & Download Inspection**: Uploads enforce workspace allowlists (≤ 10 files, ≤ 25 MiB/file, ≤ 50 MiB total) and warn on sensitive filenames; downloads check 39 dangerous extensions, dangerous MIME types, executable magic headers (`MZ`, `ELF`, `Mach-O`, `#!`, `.lnk`), and size caps (`PILOT_BROWSER_MAX_DOWNLOAD_BYTES`, default 50 MiB).

---

## Related Documentation

- [Security & Privacy](security.md#3-browser-privacy--security-boundaries) — Full browser privacy and redaction rules
- [Skills, Rules & Slash Commands](skills-and-rules.md) — The built-in `ego-browser` skill and `/ego-browser` command
- [Configuration Reference](configuration.md#browser-automation--ego-lite) — All `PILOT_BROWSER_*` and `PILOT_EGO_BIN` settings
- [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) — How host-side `browserEvidence` is recorded in completion bundles
- [Troubleshooting & FAQ](troubleshooting.md#5-browser-cdp--ego-lite) — Diagnosing Chromium, CDP, or Ego Lite issues
