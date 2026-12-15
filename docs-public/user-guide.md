# User Guide

[English](user-guide.md) | [简体中文](zh-CN/user-guide.md)

> Last updated: 2026-12-15

This guide covers daily workflows in the Pilot workbench across Web and Electron Desktop: organizing projects and sessions, controlling execution modes and slash commands, handling approvals and mid-run corrections, reviewing code diffs and checkpoints, automating browsers, and managing models, schedules, and backups.

For first-time installation see [Getting Started](getting-started.md). For full environment variables and YAML settings see [Configuration Reference](configuration.md).

---

## 1. Projects, Sessions & Sidebar Navigation

### Projects & Multi-Directory Workspaces
- Organize sessions under **Projects**, each binding **up to 12 directories** via native OS folder pickers or the built-in server directory browser fallback.
- Every project records its initial Git baseline and supports project-level security/sandbox presets (`inherit`, `READ_ONLY`, `WORKSPACE_WRITE`, `FULL_ACCESS`).
- Deleting a session or project removes its internal documents, exports, and managed browser evidence while leaving your workspace source files untouched.

### Sidebar Session States & Filtering
- Filter sessions by **`All` / `Active` / `Action Needed` / `Unread`**, pin priority threads, or archive finished work.
- Each sidebar row displays a persistent right-aligned timestamp alongside compact status indicators:
  - Active runs show a single-row spinner beside the timestamp.
  - Pending approvals or user-choice prompts surface compact action capsules and cross-session banners.
  - Paused, interrupted, failed, and unread sessions display minimal semantic icons; completed and canceled sessions stay visually quiet.
- Monitor concurrent sessions operating on overlapping directories using the **Workspace Coordination Board** (exclusive directory leases with TTL expiration, lease handoff, and stall watchdogs).
- Press **`Cmd/Ctrl + /`** anytime to open the grouped keyboard shortcut reference, or open the Command Palette for quick workspace/IDE/terminal actions.

### Scratchpad Ideas & Doro Companion Workbench
- **Scratchpad Ideas**: Capture session-scoped notes beside the composer while a run is active. Scratchpad notes are never auto-sent; click any note to insert it into the composer when ready.
- **Doro Task Workbench**: The optional desktop/web companion pet provides quick access to an executable task workbench without interrupting your active thread.

---

## 2. Execution Controls: Modes, Slash Commands & Queues

### `plan` vs. `act` Modes (`Shift+Tab`)
Press **`Shift+Tab`** in the composer to toggle between:
- **`plan` (Read-Only Planning)**: Strips all write and side-effect tools (including deferred tools) at tool-assembly time and enforces `READ_ONLY` permission checks.
- **`act` (Execution)**: Enables workspace edits, commands, and browser actions subject to your active permission and sandbox settings.

The `plan`/`act` choice is attached **per message**, including queued follow-ups and resumed runs. Commands that inherently perform interactive actions—such as `/ego-browser` or invoking the `ego-browser` skill—automatically switch the turn into `act` mode.

### Slash Commands & Composer Chips
Type `/` in the composer to pick built-in modes, quick prompts, or enabled skills. Selected modes and skills render as structured chips directly inside the composer.

| Slash Command | Kind | Behavior |
| --- | --- | --- |
| `/plan [goal]` | Mode | Read-only analysis and executable plan drafting before editing code |
| `/goal [objective]` | Mode | Multi-step autonomous execution with independent completion verification |
| `/review [scope]` | Mode | Fixed independent code-review protocol with read-only tools only |
| `/browser [URL or task]` | Mode | Delegates web inspection or actions to the isolated `browser_agent` |
| `/ego-browser [URL or task]` | Mode | Routes this turn's `browser_agent` to local **Ego Lite** without changing global browser settings |
| `/teamwork [task]` | Mode | Splits complex tasks across parallel subagents in isolated Git worktrees with serial merge & review |
| `/swarm [objective]` | Mode (Advanced) | Shared message-board coordination where subagents claim tasks and communicate via `@mention` |
| `/pipeline [name args]` | Mode (Advanced) | Executes reusable multi-agent review or test-then-fix YAML pipelines |
| `/grill-me [proposal]` | Mode | Strictly read-only interactive design interview asking one focused question at a time |
| `/boost [problem]` | Mode | Multi-hypothesis deep reasoning with adversarial checks and a hypothesis ledger |
| `/btw <question>` | Mode | Side-channel read-only question answered without interrupting or editing the main run |
| `/effort <level> [task]` | Mode | Sets per-turn reasoning effort (`auto`, `off`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`) |
| `/compact [focus]` | Mode | Runs immediate context compaction to reclaim context window space |
| `/schedule [spec]` | Mode | Opens schedule management or drafts a recurring/one-shot schedule |
| `/test`, `/fix`, `/run`, `/explain` | Quick Prompt | Expands into structured testing, failure-fixing, verification, or code-explanation prompts |
| `/<skill-name>` | Skill | Activates any built-in, project, user, or external-compat skill (skills without an explicit `command` fall back to `/<name>`) |

For full rule and skill mechanics, see [Skills, Rules & Slash Commands](skills-and-rules.md).

### Message Queueing, Steering & Attachments
- **Follow-Up Queue**: Submit follow-up messages while a run is active. Each queued item preserves its own `plan`/`act` mode, attached skills, files, and acceptance criteria. You can pause/resume the queue, reorder items, edit drafts, or take back queued messages before dispatch.
- **Mid-Run Steering (**Correct Now**)**: Steer an active run immediately without clobbering queued follow-up tasks.
- **Attachments**: Drag-and-drop or paste files into the composer (default **32 MiB/file**, **64 MiB/message**; configurable via `pilot.attachments.*`). Only PNG, JPEG, WebP, and GIF images are forwarded as vision inputs; documents and archives are parsed/previewed safely.

### Approvals & Resilience
- **Inline Diff Approvals**: Edit approvals display inline diffs and support rejection with a reason, batch low-risk approvals, workspace prefix allow rules, and keyboard shortcuts (`Alt+1..9`, `Alt+Y`, `Alt+N`).
- **Desktop Popout Alerts**: When the Electron desktop window is unfocused or minimized, Pilot raises an always-on-top approval/choice alert with direct Approve/Reject actions plus OS dock/taskbar attention cues.
- **Transient Fault Resilience**: Built-in retry handles HTTP 429/5xx tiered backoff (respecting `Retry-After`), sleep/wake budget compensation, and bounded SSE auto-reconnect with cursor replay.

### Context Compaction, Rules & Long-Term Memory
- **Two-Stage Context Compaction**: Manual (`/compact [focus]`) or automatic compaction protects warm Prompt Caching prefixes by keeping history append-only below 80% utilization and preserving active `use_skill` payloads during pruning.
- **Project Rules & Memory**: Project rules load `AGENTS.md` (with `@import` and monorepo subdirectory support) and `.pilot/rules`. Long-term memory is kept in a separate budget via `MEMORY.md`: the agent's `remember` tool writes reviewable candidate drafts only, while `read_memory` performs keyless local weighted retrieval.

---

## 3. Code Intelligence, Diffs, Checkpoints & Preview

### Built-In Code Intelligence & Git Tools
- **`code_symbol`**: Workspace symbol outline and cross-file definition lookup backed by `CodeIndex` / `CodeGraph` (see [Code Index Evaluation](index-evaluation.md)).
- **`code_diagnostics`**: Runs targeted local diagnostics for Maven, Gradle, TypeScript (including monorepo-local `tsc`), Go (`go vet`), Python (`pyright`/`ruff`), and Rust (`cargo check`).
- **Read-Only Git & Isolated Worktrees**: Parallel `git_status`, `git_diff`, and `git_log` tools; isolated Git worktrees for parallel agent edits with explicit three-way merge handback.

### Resilient Edits & Time-Travel Checkpoints
- `edit_file` requires exact matches with a unique trailing-whitespace/relative-indent fallback (ambiguous matches are rejected). `delete_file` and `move_file` integrate with pre-write snapshots.
- **Checkpoints** let you rewind **code only**, **conversation only**, or **both**. Before restoring files, Pilot validates snapshot fingerprint chains and refuses to silently overwrite conflicting manual edits made outside Pilot.

### Changes Panel, Deliverables & Universal Preview
- **Changes Panel**: Inspect workspace diffs, stage selected files, generate deterministic keyless commit messages, and commit using UTF-8 safe `git commit --only -F -`.
- **Universal Zero-Dependency Preview**: Inspect syntax-highlighted code (CodeMirror 6), PDF (`pdfjs-dist`), images/audio/video, structured DOCX/XLSX/PPTX (including evaluated spreadsheet formula values), and `.zip`/`.jar`/`.war`/`.epub` archive manifests.
- **Office Deliverables**: The `office` tool creates and verifies structured XLSX, PPTX, DOCX, and PDF work products directly inside the Deliverables panel.

![Pilot work product preview](images/pilot-work-product-desktop.png)

---

## 4. Browser Automation, Web Search & MCP

### Browser Engines & Subagent
Pilot supports three browser engines configured in **Settings → Browser** (`PUT /api/settings/browser`):
1. **`builtin` (default)**: Managed Playwright Chromium rendered inside the right-hand **Browser** panel with interactive mouse/keyboard control, Take Control preemption, human `handoff`, and `.replay.json` session recordings with drag-box coordinate annotations.
2. **`cdp`**: Attaches to a loopback Chrome/Edge remote debugging port (`PILOT_BROWSER_CDP`) restricted strictly to configured `allow-hosts`.
3. **`ego` (Ego Lite)**: Bridges to local `ego-browser` to reuse logged-in sessions while preserving Pilot's host policies, sensitive-page handoffs, and CDP destructive-call blocks. Even when your global engine is `builtin`, typing `/ego-browser` routes just that turn to Ego Lite.

For in-page JS execution, `evaluate` always requests approval first; approving via the site-scoped button stores an action-scoped rule (`browser(evaluate:https://host)`) in `~/.pilot/workspace-allow.json` that never unlocks uploads, downloads, or sensitive pages.

See [Browser Automation & Ego Lite](browser-automation.md) for the complete architecture and controls.

### Keyless-First Web Search & Fetch
- **`web_search`** works without API keys via a lazy-started local **SearXNG** instance with automatic fallback to public read-only APIs (Wikipedia, GitHub, StackOverflow, Hacker News, arXiv, OpenAlex). You can optionally configure keys for **Bocha**, **Tavily**, **Brave**, **Serper**, or **Exa** in **Settings → Search** or via environment variables.
- **`web_fetch`** decodes UTF-8/GBK/GB18030 content, extracts `<article>`/`<main>`, enforces a 2 MiB body cap, and re-validates SSRF boundaries on every redirect hop (up to 5 hops).

### MCP Servers
- Supports both **`stdio`** and **Streamable HTTP / SSE** transports (`Mcp-Session-Id`, JSON/SSE replies, legacy SSE 405 fallback).
- Includes one-click keyless templates (Filesystem, Fetch, Git, Memory, Sequential Thinking, Context7) and cryptographic config + tool-definition pinning ([MCP Trust Model](design-mcp-trust.md)).

---

## 5. Model Presets, Failover & Voice Input

- **Presets & Picker**: Save multiple model presets (cloud + local) and switch from **Settings → Model** or the composer `ModelPicker`.
- **Automatic Backup Failover**: Mark any preset as a fallback (for example, Cloud API → local Ollama). Pilot fails over on exhausted HTTP 429/401/402/403 or transport drops without mutating your global default—and never blindly fails over on 400 bad requests, context overflow, or user cancellation.
- **Voice Input**: Choose `Auto`, keyless browser Web Speech API, or an OpenAI-compatible / local `whisper.cpp` / `faster-whisper` transcription endpoint (`PILOT_VOICE_MODEL`, `PILOT_VOICE_MAX_RECORDING_SECONDS`).

---

## 6. Scheduled Tasks, Notifications & Backups

- **Schedules**: Run recurring or one-shot prompts while the Pilot server is online using each schedule's saved timezone with deterministic DST handling (repeated fall-back times run once; skipped spring-forward times are skipped).
- **Notifications**: Desktop alerts plus `Idempotency-Key` webhooks with up to 6 delivery retries without re-running the underlying task.
- **Backups & Diagnostics**: Trigger verified backups or download redacted diagnostic bundles (`sanitized=true`) under **Settings → Diagnostics**. For offline restore and rollback commands, see [Deployment & Operations](deployment-and-operations.md#6-backup-offline-restore--rollback).

---

## Related Documentation

- [Configuration Reference](configuration.md) — Complete environment variables, YAML profiles, and `.pilot/` layout
- [Skills, Rules & Slash Commands](skills-and-rules.md) — Custom skills, external skill discovery, and `AGENTS.md`
- [Browser Automation & Ego Lite](browser-automation.md) — Browser engines, `/ego-browser`, replays, and privacy rules
- [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) — Auditing deliverables and handing off tasks
- [Troubleshooting & FAQ](troubleshooting.md) — Common runtime issues and diagnostic steps
