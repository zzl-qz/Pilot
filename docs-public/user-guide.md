# User Guide

[English](user-guide.md) | [简体中文](zh-CN/user-guide.md)

> Last updated: 2026-12-15

This guide covers daily workflows in Pilot's **Wave 4 workbench** across Web and Electron Desktop: organizing projects and multi-session sidebars, working with the Doro task workbench and Generative UI cards, controlling execution modes and slash-command chips, handling approvals and mid-run corrections, reviewing diffs and Shadow Git checkpoints, automating browsers (including Ego Lite), and managing 12-provider models, schedules, and backups.

For first-time installation see [Getting Started](getting-started.md). For full environment variables and YAML settings see [Configuration Reference](configuration.md).

---

## 1. Projects, Sidebar States & Workbench UX

### Projects & Multi-Directory Workspaces
- Organize sessions under **Projects**, each binding **up to 12 directories** via native OS folder pickers or the built-in server directory browser fallback.
- Every project records its initial Git baseline and supports project-level security/sandbox presets (`inherit`, `READ_ONLY`, `WORKSPACE_WRITE`, `FULL_ACCESS`).
- Deleting a session or project removes its internal documents, exports, and managed browser evidence while leaving your workspace source files untouched.

### Antigravity / Codex-Style Sidebar Session States & Filtering
- Filter sessions using the segmented pills **`All` / `Active` / `Action Needed` / `Unread`**, pin priority threads, or archive finished work.
- Each sidebar row uses a single-row layout with a persistent right-aligned timestamp (`Just now`, `2m`, `5m`, etc.) paired with crisp semantic indicators:
  - Active runs display a single-row Codex-style spinner beside the timestamp.
  - Pending approvals and user-choice prompts surface compact high-contrast action capsules (`Pending Approval` / `Pending Choice`) and cross-session banners.
  - Paused, interrupted, failed, and unread sessions show minimal semantic icons and unread dots; completed and canceled sessions stay visually quiet.
- Monitor concurrent sessions operating on overlapping directories using the **Workspace Coordination Board** (exclusive directory leases with TTL expiration, non-Git deadlock-free coordination, lease handoff, and stall watchdogs).
- Press **`Cmd/Ctrl + /`** anytime to open the grouped keyboard shortcut reference, or open the Command Palette for quick workspace/IDE/terminal actions.

![Pilot multi-session sidebar status rings, filter pills, and live sandboxed inline-diff Approval Dock](images/pilot-inbox-desktop.png)
*Desktop sidebar showcasing Antigravity/Codex single-row status rings, filter pills (`All / Active / Action Needed / Unread`), pending approval & choice capsules, and a live sandboxed `RateLimitFilter.java` inline-diff Approval Dock.*

### Wave 4 Design System, Generative UI & Thread Ergonomics
- **Pure Neutral Dark & Daytime Light Themes**: Audited at `9.3/10` with zero WCAG 2.1 AA contrast failures, zero DOM overlaps, and **60fps streaming (`P99 16.8 ms`)** ([Wave 4 Visual QA](../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md)). Customize workspace ambience with **4 built-in wallpapers** or custom background images.
- **Unified Interactive Primitives**: Consistent `SelectField` dropdowns, `CopyButton` feedback across conversation blocks, Notebooks, Inspector panels, and composer docks, loading-state action buttons in Settings / Project Editor / Plan Review, and semantic global notification banners that pause auto-dismiss countdowns on hover or keyboard focus.
- **Assistant Message Blocks v3 (`protocol=3`)**: Responses stream as typed blocks supporting block-level search, bookmarks, **user message send timestamps** with click-outside auto-collapse for long prompts, **inline item-by-item Plan review annotations**, and isolated **Generative UI HTML/SVG sandbox cards** (up to 256 KB) for rich interactive diagrams and previews.

![Pilot light desktop workbench with active streaming turn, markdown table, CopyButton code block, and status bar](images/pilot-workbench-light-desktop.png)
*Daytime light-theme Wave 4 workbench displaying an active streaming turn, structured markdown table, syntax-highlighted TypeScript code block with CopyButton, edited-files strip, and bottom sandbox/model/budget status bar.*

### Scratchpad Ideas & Doro Executable Task Workbench
- **Scratchpad Ideas**: Capture session-scoped notes beside the composer while a run is active. Scratchpad notes are never auto-sent; click any note to insert it into the composer when ready.
- **Doro Executable Task Workbench (`PetDoroWorkbench`)**: The optional Web/Desktop companion pet doubles as a live, executable mini-workbench—complete with pet bubble prompts, sizing/position preferences in Settings, context-aware quick actions (reacting to changed files, plan progress, and run outcome), slash-command & skill autocomplete, unread Result Inbox counts, upcoming schedule status, and one-click scratchpad capture without interrupting your main thread.

---

## 2. Execution Controls: Modes, Slash Chips & Queues

### `plan` vs. `act` Modes (`Shift+Tab`) & Smart-Direct Default
Press **`Shift+Tab`** in the composer to toggle between:
- **`plan` (Read-Only Planning)**: Strips all write and side-effect tools (including deferred tools) at tool-assembly time and enforces `READ_ONLY` permission checks. Supports inline item-by-item Plan review annotations before executing.
- **`act` (Execution)**: Enables workspace edits, commands, and browser actions subject to your active permission and sandbox settings.

By default, Pilot uses the **Smart-Direct workflow** (`pilot.workflow.plan-approval-before-edit=false`) so routine `act` requests execute without unnecessary plan-gate stalls; enable pre-edit plan approval anytime in Settings or prefix a turn with `/plan`. The `plan`/`act` choice is attached **per message**, including queued follow-ups and resumed runs. Interactive browser commands such as `/ego-browser` automatically switch the turn into `act` mode.

### Slash Commands & Inline Composer Chips
Type `/` in the composer to pick built-in modes, quick prompts, or enabled skills. Selected modes and skills render directly as removable **inline chips** inside the composer input alongside attached file chips.

![Pilot composer with slash command and skill picker open highlighting /ego-browser and attached file chip](images/pilot-skills-composer-desktop.png)
*Composer `/` popover highlighting `/ego-browser` under installed skills alongside `/design-review`, `/spring-audit`, `/release-check`, `/boost`, progressive `/swarm` & `/pipeline` hints, and an attached draft file chip (`checkout-qa-plan.md`).*

| Slash Command | Kind | Behavior |
| --- | --- | --- |
| `/plan [goal]` | Mode | Read-only analysis and executable plan drafting with inline item annotations |
| `/goal [objective]` | Mode | Multi-step autonomous execution with independent completion verification |
| `/review [scope]` | Mode | Fixed independent code-review protocol with read-only tools only |
| `/browser [URL or task]` | Mode | Delegates web inspection or actions to the isolated `browser_agent` |
| `/ego-browser [URL or task]` | Mode | Routes this turn's `browser_agent` to local **Ego Lite** without changing global browser settings |
| `/teamwork [task]` | Mode | Splits complex tasks across parallel subagents in isolated Git worktrees with serial 3-way merge & review |
| `/swarm [objective]` | Mode (Advanced) | Shared message-board coordination (`SwarmBoard`) where subagents claim tasks and communicate via `@mention` |
| `/pipeline [name args]` | Mode (Advanced) | Executes reusable multi-agent review or test-then-fix YAML pipelines |
| `/grill-me [proposal]` | Mode | Strictly read-only interactive design interview asking one focused question at a time |
| `/boost [problem]` | Mode | Multi-hypothesis deep reasoning with adversarial checks and a hypothesis ledger |
| `/btw <question>` | Mode | Side-channel read-only question answered without interrupting or editing the main run |
| `/effort <level> [task]` | Mode | Sets per-turn reasoning effort (`auto`, `off`, `minimal`, `low`, `medium`, `high`, `xhigh`, `max`) |
| `/compact [focus]` | Mode | Runs immediate context compaction to reclaim context window space |
| `/schedule [spec]` | Mode | Opens schedule management or drafts a recurring/one-shot schedule |
| `/test`, `/fix`, `/run`, `/explain` | Quick Prompt | Expands into structured testing, failure-fixing, verification, or code-explanation prompts |
| `/<skill-name>` | Skill | Activates any built-in (25), project, user, or external-compat skill (skills without explicit `command` fall back to `/<name>`) |

For full rule and skill mechanics, see [Skills, Rules & Slash Commands](skills-and-rules.md).

### Message Queueing, Steering & Attachments
- **Follow-Up Queue**: Submit follow-up messages while a run is active. Each queued item preserves its own `plan`/`act` mode, attached skills, files, and acceptance criteria. Pause/resume, reorder, edit drafts, or pull back queued messages before dispatch.
- **Mid-Run Steering (**Correct Now**)**: Steer an active run immediately without clobbering queued follow-up tasks.
- **Attachments**: Drag-and-drop or paste files into the composer (default **32 MiB/file**, **64 MiB/message**; configurable via `pilot.attachments.*`). Only PNG, JPEG, WebP, and GIF images are forwarded as vision inputs; documents and archives are parsed/previewed safely.

### Approvals & Resilience
- **Inline Diff Approvals**: Edit approvals display syntax-highlighted inline diffs, active sandbox status badges (`In Sandbox`), rejection with a reason, batch low-risk approvals, workspace prefix allow rules, and keyboard shortcuts (`Alt+1..9`, `Alt+Y`, `Alt+N`).
- **Desktop Popout Alerts**: When the Electron desktop window is unfocused or minimized, Pilot raises an always-on-top approval/choice alert with direct Approve/Reject actions plus OS dock/taskbar attention cues.
- **Transient Fault Resilience**: Built-in retry handles HTTP 429/5xx tiered backoff (respecting `Retry-After`), sleep/wake budget compensation, standard `event:heartbeat` SSE frames (preventing 45-second false disconnects), and bounded SSE auto-reconnect with cursor replay.

### Context Compaction, Rules & Long-Term Memory
- **KV-Cache-Preserving Context Budget & Automatic Local Extractive Compaction**: Keeps history strictly append-only below 80% utilization (measured at **98.06%** KV hit on append-only main turns). When compaction triggers, Pilot runs **keyless automatic local extractive compaction** for DeepSeek Flash/V4 (and optionally for other models) instead of calling a separate summarization model—cutting uncached tokens by **-13.7%** while preserving active `use_skill` payloads mid-run.
- **Project Rules & Memory**: Project rules load `AGENTS.md` (with `@import` and monorepo subdirectory support) and `.pilot/rules`. Long-term memory uses a separate budget via `MEMORY.md`: the agent's `remember` tool writes reviewable candidate drafts only, while `read_memory` performs keyless local weighted retrieval.

---

## 3. Code Intelligence, Edits, Checkpoints & Work Products

### Built-In Code Intelligence, Localization & Git Tools
- **`PreFlightLocator` & `code_symbol`**: Zero-token pre-flight file and Chinese UI-copy → i18n localization (`0–7 ms` latency) paired with `CodeIndex` / `CodeGraph` symbol outlines, cross-file definitions (`36–55 µs` warm lookups on 2,839 files), and `RepoMap` (`code_symbol mode=map`). See [Code Index & Localization Evaluation](index-evaluation.md).
- **`InlineCodeDiagnostics`, `code_diagnostics` & LSP 3.17**: Immediate post-edit diagnostics (`6–32 ms`), targeted project diagnostics for Maven, Gradle, TypeScript (local `tsc`), Go (`go vet`), Python (`pyright`/`ruff`), and Rust (`cargo check`), plus optional **LSP 3.17** Pull diagnostics through a single shared `LspPool`.
- **Read-Only Git & Isolated Worktrees**: Parallel `git_status`, `git_diff`, and `git_log` tools; isolated Git worktrees for parallel `/teamwork` / `/swarm` edits with explicit three-way merge handback.

### Fast Resilient Edits & Shadow Git Time-Travel Checkpoints
- **`edit_file` & `write_file`**: `edit_file` uses unique `old_string` matching (no longer forcing redundant full-file re-reads on unique hunks; `ReadTracker` merges multi-hunk unread ranges with wide-window hints), while dedicated `write_file` handles clean full-file rewrites alongside `delete_file` and `move_file`.
- **Checkpoints**: Backed by **Shadow Git crash-safe pre-write snapshots**, checkpoints let you rewind **code only**, **conversation only**, or **both**. Before restoring files, Pilot validates snapshot fingerprint chains and refuses to silently overwrite conflicting manual edits made outside Pilot.

### Changes Panel, Work Products & Universal Preview
- **Changes Panel**: Inspect syntax-highlighted unified diffs (with wrapped-line virtualization), stage selected files, generate deterministic keyless commit messages, and commit using UTF-8 safe `git commit --only -F -`.
- **Universal Zero-Dependency Preview**: Inspect syntax-highlighted code (CodeMirror 6), PDF (`pdfjs-dist`), images/audio/video, structured DOCX/XLSX/PPTX (including evaluated spreadsheet formula values), and `.zip`/`.jar`/`.war`/`.epub` archive manifests.
- **Work Products & Office Deliverables**: The `office` tool creates and verifies structured XLSX, PPTX, DOCX, and PDF deliverables alongside markdown reports right inside the **Work Products** inspector, bound to `ValidationLedger` verdicts.

![Pilot dark desktop workbench with verified Work Product inspector and green verification strip](images/pilot-work-product-desktop.png)
*Active completed session with edited-files summary (`+26 -2`), passing verification checks, green `Verified` strip, and right-hand Work Products inspector displaying a verified markdown acceptance report with preview, review, and download controls.*

---

## 4. Browser Automation, Web Search & MCP

### Browser Engines & Subagent
Pilot supports three browser engines configured in **Settings → Browser** (`PUT /api/settings/browser`):
1. **`builtin` (default)**: Managed Playwright Chromium (3-anchor v2 targeting, ARIA tree sensitive-field masking, multi-tab popup reclaim, `storageState`, network mock) rendered inside the right-hand **Browser** panel with Take Control preemption, human `handoff`, and `.replay.json` session recordings with drag-box coordinate annotations.
2. **`cdp`**: Attaches to a loopback Chrome/Edge remote debugging port (`PILOT_BROWSER_CDP`) restricted strictly to configured `allow-hosts`.
3. **`ego` (Ego Lite)**: Bridges to local `ego-browser` to reuse logged-in sessions while preserving host policies, sensitive-page handoffs, and CDP destructive-call blocks. Even when your global engine is `builtin`, typing `/ego-browser` routes just that turn to Ego Lite and releases active control automatically at turn end (`releaseTurnControl()`).

For in-page JS execution, `evaluate` always requests approval first; approving via the site-scoped button stores an action-scoped rule (`browser(evaluate:https://host)`) in `~/.pilot/workspace-allow.json` that never unlocks uploads, downloads, or sensitive pages. See [Browser Automation & Ego Lite](browser-automation.md) for full details and screenshots.

### Keyless-First Web Search & Fetch
- **`web_search`** works without API keys via a lazy-started local **SearXNG** instance with automatic fallback to public read-only APIs (Wikipedia, GitHub, StackOverflow, Hacker News, arXiv, OpenAlex). Optionally configure keys for **Bocha**, **Tavily**, **Brave**, **Serper**, or **Exa** in **Settings → Search** or via environment variables.
- **`web_fetch`** decodes UTF-8/GBK/GB18030 content, extracts `<article>`/`<main>`, enforces a 2 MiB body cap, and re-validates SSRF boundaries on every redirect hop (up to 5 hops).

### MCP Servers
- Supports both **`stdio`** and **Streamable HTTP / SSE** transports (`Mcp-Session-Id`, JSON/SSE replies, legacy SSE 405 fallback).
- Includes one-click keyless templates (Filesystem, Fetch, Git, Memory, Sequential Thinking, Context7) and cryptographic config + tool-definition pinning ([MCP Trust Model](design-mcp-trust.md)).

---

## 5. Multi-Provider Models, Failover & Voice Input

- **12-Provider `ModelAdapter` & Presets**: Save multiple cloud and local presets across **OpenAI/Codex**, **Anthropic Claude**, **Google Gemini**, **DeepSeek**, **Zhipu/Z.ai GLM (incl. Coding Plan)**, **Qwen**, **Kimi**, **OpenRouter**, **Groq**, **Mistral AI**, **MiniMax**, **xAI Grok**, and keyless local servers (Ollama, LM Studio, llama.cpp, vLLM). Switch presets or per-turn reasoning effort from **Settings → Model** or the composer `ModelPicker`.
- **Automatic Backup Failover**: Mark any preset as a fallback (for example, Cloud API → local Ollama). Pilot fails over on exhausted HTTP 429/401/402/403 or transport drops without mutating your global default—and never blindly fails over on 400 bad requests, context overflow, or user cancellation.
- **Voice Input**: Choose `Auto`, keyless browser Web Speech API, or an OpenAI-compatible / local `whisper.cpp` / `faster-whisper` transcription endpoint (`PILOT_VOICE_MODEL`, `PILOT_VOICE_MAX_RECORDING_SECONDS`).

---

## 6. Scheduled Tasks, Notifications & Backups

- **Schedules Workbench**: Run recurring or one-shot prompts while the Pilot server is online using each schedule's saved timezone with deterministic DST handling (repeated fall-back times run once; skipped spring-forward times are skipped). Each schedule tracks status (`Pending`, `Waiting`, `Completed`, `Action Needed`), binds its own model preset & reasoning effort, runs in an isolated Git worktree with recorded baseline commit, and exposes one-click rescheduling and execution history.
- **Notifications**: Desktop alerts plus `Idempotency-Key` webhooks with up to 6 delivery retries without re-running the underlying task.
- **Backups & Diagnostics**: Trigger verified backups or download redacted diagnostic bundles (`sanitized=true`) under **Settings → Diagnostics**. For offline restore and rollback commands, see [Deployment & Operations](deployment-and-operations.md#6-backup-offline-restore--rollback).

![Pilot Schedules and Automation workbench dialog showing 4 task states, model and reasoning controls, isolated worktree path, and execution history](images/pilot-schedules-automation-desktop.png)
*Schedules & Automation workbench dialog showing scheduled tasks across lifecycle states, per-schedule model and reasoning-effort selectors, isolated worktree path & baseline commit, reschedule actions, and run history.*

---

## Related Documentation

- [Configuration Reference](configuration.md) — Complete environment variables, YAML profiles, and `.pilot/` layout
- [Skills, Rules & Slash Commands](skills-and-rules.md) — Custom skills, external skill discovery, and `AGENTS.md`
- [Browser Automation & Ego Lite](browser-automation.md) — Browser engines, `/ego-browser`, replays, and privacy rules
- [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) — Auditing deliverables and handing off tasks
- [Troubleshooting & FAQ](troubleshooting.md) — Common runtime issues and diagnostic steps
