# Changelog

All notable changes to Pilot are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Pilot is currently in **Development Preview** (`0.0.1-SNAPSHOT` on Maven, `0.2.7-preview` on Android companion) with no published SemVer release tags yet; entries below are grouped chronologically by real engineering milestones recorded in `git log`.

---

## [Unreleased] — 2026-12 (Development Preview)

### Added
- **Codex-Parity Coding Engine Overhaul & 5-Task Head-to-Head Showdown** (`2b36f4a3..a3313ca4`, `29805f17..7830cbae`, `9460a80d..59ccac02`):
  - **Prompt Cache Stability & Spillover (`9460a80d`, `db9d4ebb`, `e2d81dd5`)**: Extended `prompt_cache_key` to `gpt-4*`/`gpt-5*`/`gpt-6*`/`o1/o3/o4*`/`codex*` and OpenAI-compatible relays; froze per-run `runDate` and coalesced compaction cooldown boundaries; added cross-tool `ToolOutputSpillover` head/tail compaction with temp file handles; classified transient upstream streaming relay blips (`Upstream access forbidden`, `Upstream service temporarily unavailable`, `"retryable": true`) as auto-retryable `TRANSIENT` errors while keeping real 401/403 API-key errors fail-fast.
  - **Core Tool Surface Slimming & Multi-Module Service Harness (`c22e9f97`..`a3313ca4`, `29805f17`..`f89cf114`)**: Trimmed core tool exposure (`27 → 13`) with `manage_service` promoted to core; added multi-module Maven Reactor service detection, startup-order inference, Docker fallback, loopback low-port (`:80`) readiness fixes, bare-root `/` non-5xx HTTP readiness, structured OS sandbox denial diagnostics, and `<state_snapshot>` compaction preservation.
  - **OS-Sandbox Shell Liberation & Failure Digests (`a9a67bdb`, `8b77ef81`, `747037c0`, `204b90f0`)**: Added `CurlCommandPolicy` and `CommandSensitiveArgumentGuard` enabling loopback-only `curl -c/-b/-D/-o /tmp/...` with zero false `AUTO` approvals while preserving SSRF `-L`, `--proxy`, `@file`, and non-loopback red-team blocks; allowed `cat`/`head`/`tail` piped into read-only filter commands in `DedicatedToolGuard`; added linear ANSI-stripped `BuildTestFailureDigest` for Maven/Gradle/npm/pytest/Cargo/Go.
  - **Atomic Multi-File Editing & 6-Language In-Process Syntax Delta (`68534247`, `ade487be`, `37713679`, `59ccac02`)**: Upgraded `edit_file` with `files: [{path, edits|create+content}]` backed by SHA-256 `EditTransaction`, `start_line`/`end_line` disambiguation, `replace_all`, placeholder `path="."` tolerance, `FastSyntaxDiagnostics` + `JsTsSyntaxScanner` (Java/JSON/JSONC/YAML/XML/JS/TS), and 4-tier V4A `apply_patch` symbol/line-window disambiguation.
  - **Deterministic Multi-Module Repo Map & Structural Symbol Nav (`c0ec4cfb`, `21ac2d62`, `eddee531`)**: Added `GoSymbolExtractor`, `RustSymbolExtractor`, linear TS function-const scanning, multi-language HTTP route extraction, cache-stable `RepoMapBuilder.buildCompactMap` wired into `RepositoryContext`, and `LspManager`-aware `CodeSymbolTool` with `<30ms` structural fallback during LSP warm-up.
  - **Turbo Browser Batch & Verification Discipline (`0ad9b355`, `cd241b10`, `233272f0`, `4b89dd81`)**: Added `BrowserBatchExecutor` (1–12 step deterministic verification chains with fail-fast masked traces and viewport screenshots), explicit `截图证据:` path surfacing in `browser_agent`, `TestFailureClassifier` (port/service collision classification), and `CompletionVerificationChecklist`.
  - **Verified Benchmark & Gate (`evaluation/CODEX_PARITY_BENCHMARK_2026-12-17.md`)**: Passed **5/5** production coding tasks (**33/33** atomic checks on `gpt-6-sol`), lifting `rover-fullstack` cache hit from `38.9% → 78.5%` (`483s` timeout → `288.3s` single-run PASS), cutting `rover-boot` requests `-62%` & input tokens `-75%` (`9 → 0` approvals), and outperforming `codex-cli 0.147.0` on B3 (`7/7` vs `6/7`) and B5 (`6/6` vs `4/6`); full Java reactor verified **4,153** tests + `RegexSafetyArchitectureTest`.
- **Tauri v2 Native Desktop Migration & Regex Safety Guard** (`15330521`..`e0cf9d91`):
  - Replaced the legacy Electron shell with **Tauri v2 + Rust** (`pilot-desktop-tauri`) featuring least-privilege IPC ACL, system tray, floating approval alert window, clipboard file bridge, and CI `cargo test` + `clippy` gates.
  - Eliminated recursive-alternation backtracking regexes across Java and frontend sources and enforced linear-time regex safety via `RegexSafetyArchitectureTest` and TypeScript AST guards.
- **Ego Lite Browser Integration & `/ego-browser` Routing** (`9ee25f20`, `b157b30e`, `bbdd7c39`, `7b6b7ab2`):
  - Added built-in `ego-browser` skill (`pilot-core/src/main/resources/skills/ego-browser/SKILL.md`, bringing built-in skills to **25**).
  - Added per-turn `/ego-browser` routing (`BrowserMode.parse` → `BrowserRuntime.forEgoSession()`) so `browser_agent` uses Ego Lite without altering global browser engine configuration, forcing `act` mode from the web composer.
  - Added `BrowserBackend.releaseTurnControl()`, sub-channel tab synchronization, and bridge lifecycle hardening.
- **External User-Compatible Skills Discovery** (`b157b30e`, `7b6b7ab2`):
  - Added `pilot.skills.discover-user-compat` (`PILOT_SKILLS_DISCOVER_USER_COMPAT`, default `true`) scanning `~/.agents/skills`, `~/.agent/skills`, `~/.claude/skills`, and `~/.cursor/skills` while preserving Pilot-directory precedence and protecting external directories from uninstall deletion.
  - Added `/<name>` slash-command fallback in the web composer for external skills without an explicit `command`, avoiding conflicts with built-in system commands.
- **Workbench UI Primitives, Wave 4 Visual QA & Session State Overhaul** (`07368aaf`, `02d851d2`, `8ef96803`, `080861ce`..`ffb769dd`, `456a217f`, `e97f1e9c`):
  - Completed Wave 4 Design System & Visual QA (`VERDICT: APPROVE` across 36 Chromium + Electron scenarios: 0 DOM overlaps, 0 WCAG 2.1 AA contrast failures, 60fps streaming at `P99 16.8ms`, pure neutral dark surfaces `|B - R| <= 4`, main CSS gzip `-9.7%`).
  - Added Generative UI HTML/SVG sandbox cards (256 KB), inline item-by-item Plan review annotations, and workspace custom wallpapers.
  - Upgraded sidebar session rows with Antigravity/Codex-style single-row spinner indicators, right-aligned persistent timestamps, compact pending-approval/choice capsules, and minimal status icons.
  - Rendered skill and mode commands as inline composer chips; expanded reusable UI primitives (`SelectField`, `CopyButton`, loading-state buttons, semantic notification banner with hover/focus countdown pause).
  - Added executable task workbench for Doro companion (`e97f1e9c`), split-pane dual-session view with isolated drafts (`456f1086`), inline multi-format IDE preview (`5c0a7d98`, `62b0a079`), and in-place queue editing/pause/reorder (`69660089`, `00b29f9c`).
- **Flash V0 → V2 Kernel, KV-Cache & Closing-Gate Upgrades** (`de9eb2ff`, `cc30ba56`, `4fd8c427`):
  - Cut Turn-1 static input overhead by **51.8%** (`17,446 → 8,412` tokens), lifted hot cross-session Turn-1 KV cache hit from **0.0% → 94.14%**, cut true uncached input by **78.1%**, and eliminated non-first-turn prefix breaks (`33.3% → 0.0%`).
  - Added `PreFlightLocator` (`0–7 ms`, 100% read hit rate in V2), `InlineCodeDiagnostics`, missing-linter soft-pass (`COMPLETED` + sanitized `> [!NOTE]`), and eliminated redundant post-green checks (`6/9 → 0/11`).
- **12-Provider `ModelAdapter`, Local Extractive Compaction & Protocol v3** (`99d011d7`..`2a79c6cc`, `cc6113f6`, `eac417c7`, `ac73f246`):
  - Shipped Assistant Message Blocks v3 (`protocol=3`, `assistant.block` / `assistant.block.preview`, block-level search/bookmarks, backward-compatible with `protocol=2`).
  - Unified `ModelAdapter` across 12 providers (OpenAI/Codex, Anthropic, Gemini, DeepSeek, Zhipu/Z.ai GLM, plus Qwen, Kimi, OpenRouter, Groq, Mistral, MiniMax, and xAI Grok) with loopback protocol replay verification (`58 → 0` missing reasoning, `73 → 0` parameter mismatches).
  - Added automatic **local extractive compaction** for DeepSeek Flash/V4 (zero extra summary model call; manual option for other models), saving 13.7% uncached input in paired A/B trials.
- **Headless CLI, ACP Execution Bridge & 104-Point Reliability Audit** (`e0a3c47a`, `17aef691`, `ac73f246`, `1a97d8a3`):
  - Added Headless CLI (`exec / -p`) and ACP execution bridge for non-interactive automation and agent protocol integration.
  - Published 104-point Local Agent Reliability audit (13 regression groups A–M), shipping host-side browser save attribution, restart lease-race hardening, and a 25 MiB log-writer hotspot fix (`>45.22s → 4.44s–5.65s`).
- **Three-Tier Command Sandboxing & Windows Runner** (`49f80c33`, `6ac4eb80`, `27dbcb03`, `8904c4ae`, `9fbd6555`, `d4e844a2`):
  - Introduced project-level and session-level three-tier sandbox modes (Read-Only / Workspace-Write / Full Access) across macOS Seatbelt, Linux bubblewrap, and Windows restricted-token runner (shared cache SID cut repeat runs from `~37s → ~0.5s`).
  - Enabled PTY device passthrough in macOS Seatbelt and Linux bubblewrap so interactive PTY commands succeed inside sandboxes.
  - Added runtime/sandbox environment visibility in Settings Diagnostics and sanitized export bundles (`083a0d97`, `7076e28e`).
- **Unified Developer Verification & Governance** (`18989398`, `3693613b`, `f06dd89a`):
  - Added cross-platform `scripts/dev-verify.mjs` (`--quick`, `--docs`, `--frontend`, `--desktop`, `--backend`, `--all`, `--dry-run`) with automatic JDK 25 detection.
  - Added `ONBOARDING.md` and `CODE_STANDARDS.md`, archived historical planning docs, and cleared baseline Spotless formatting diffs across Java modules.
- **Kernel, Indexing, Schema & Protocol Upgrades** (`694f8793`, `011fdd49`, `22e9e88e`, `65872739`, `c44bfc5a`, `b1e14ac7`, `f126ce53`, `399c47c4`, `f8b4e370`):
  - Introduced incremental `CodeIndex` / `CodeGraph` with Java/Python lexical boundaries, LSP 3.17 pull diagnostics, line-fingerprint transactional editing, `write_file` full-file rewrites, unique `old_string` fast edits, and single-source schema/SDK generation (`scripts/gen-schema.mjs`).
  - Added SQLite versioned migrations and FTS5 expression indexing; extended incremental quality gates (`scripts/quality-gate.mjs`) to `.mjs` runtimes.
  - Added cross-platform active-run sleep prevention guard tied to `RunRegistry` and Gemini/multi-gateway tool-call ID normalization.
- **MCP & Skill Ecosystem Expansion** (`559eca7d`, `d88ed9d9`, `207b8f7c`):
  - Added MCP environment-variable expansion, OAuth 2.1, SSE recovery, Resources/Prompts support, and native typed tool adapters (`pilot-kit`).
  - Added subdirectory rules, reference expansion, memory lifecycle management, lazy tool discovery, and out-of-process stdio JSON-RPC 2.0 plugin examples (`examples/plugins/hello-ts`, `examples/plugins/hello-py`).

### Changed
- **Model-Driven Verification (DSH-Aligned)**: Default production wiring no longer installs the hidden independent verification gate; the model runs checks through visible tools and the runtime records their real results. The strict `CompletionGate`, adversarial post-answer review, self-review, independent code review, lint gate, and shallow lint default to off; `SCOPED_EDIT` now permits read-only/test/build commands for verification, and `manage_service` processes persist across runs until the session or application ends.
- **Modularized Backend & Frontend Architecture** (`0dc0d6c0`, `d8be9979`, `6e675498`, `c0f02554`, `2e7cc71e`, `53fc32e3`):
  - Extracted collaborators from `AgentRunService` (`SessionContextMaintenance`), `AgentLoop`, and `SubagentService`.
  - Split monolithic frontend `api.ts`, `store.ts` concerns, and global stylesheets into domain modules while preserving cascade order.
  - Standardized defensive copies (`Copies`) and precondition assertions (`Checks`) across `pilot-core` and `pilot-server` (`19491036`, `be6c1199`).
- **Smart-Direct Workflow Default & `AUTO` Mode Alignment** (`2a99333a`, `cb1d70e0`, `cff7cf96`):
  - Switched default workflow (`pilot.workflow.plan-approval-before-edit`) to `false` (smart direct execution with independent verification; `/plan` or settings toggle enables pre-edit plan approval).
  - Aligned `AUTO` permission tier with Full Access command semantics (stopping confirmation prompts on ordinary commands while strictly preserving `CommandRiskGuard` hard redlines against destructive root/home/workspace/out-of-workspace deletion; `AUTO_EDIT`, `ASK`, and `READ_ONLY` continue to gate commands).

### Fixed
- Fixed SSE heartbeat frames to emit standard `event:heartbeat` to eliminate false 45-second disconnect warnings (`c2a7ad44`).
- Fixed unbounded static caches in `MemoryStore`, `OsSandbox`, and `BrowserSubagentTool` (`f87ef816`), plus `BrowserControlService` SSE disconnect lock leaks (`ef5990b0`).
- Fixed subagent cancellation cascade, command registration, and worktree handback defects (`7888dad3`).
- Fixed `detached-window.mjs` inclusion in desktop release packaging manifest (`b7018a59`) and Windows endpoint secret file ACL handling (`0374bdfe`).
- Fixed `apply_patch` unambiguous out-of-order hunk reordering (`ff87270b`) and `ReadTracker` multi-hunk unread-window aggregation (`e9cb07b5`).
- Fixed `TempInitializer` `pilot.data.dir` leakage across JVM tests (`fddda674`) and mixed-language repository stale Surefire report reads (`3b896145`).

---

## [2026-11] — Benchmarks, MCP Trust, Event Stream v2 & Mobile 0.2.7-preview

### Added
- **Multi-SWE-bench-flash Evaluation Suite & Harness Gains** (`233dbcaf`, `9b862d35`):
  - Archived reproducible 40-task Multi-SWE-bench-flash harness (`evaluation/multi-swe-bench/`) with sanitized Docker execution (`0/104` anti-cheat violations) and paired interleaved A/B reporting (`50.0% → 60.0%` official `pass@1`; Java subset `50.0% → 75.0%`).
- **MCP Double-Layer SHA-256 Trust Store** (`bda4f568`, `0b79fce6`, `c25ae97f`, `54cecb27`, `b08a9479`):
  - Added SHA-256 pinning for MCP server launch configs and discovered tool definitions, approve-and-trust cards, JSON batch import, connection test API, and external content delimiting (`0a1ee8db`).
- **Zero-Jitter Streaming & Diff Review** (`eabda578`, `9530d30a`):
  - Overhauled conversation rendering with zero-jitter streaming, word-level split diff review, on-demand tool output/patch loading (`abc7b57d`, `e744c9a5`), and automatic history prefetch (`888e8f23`).
- **Event Stream Protocol v2 & Submission Receipts**:
  - Upgraded SSE replay (`protocol=2`) with `stream.ready` / `stream.reset` / `stream.preview` / large-event references, 100k-event SQLite replay optimization, and durable idempotent submission receipts.
- **Attachments & `read_attachment`** (`d132187b`, `f5966850`, `6a7f0b92`, `b64da2f1`):
  - Added streaming body-limit enforcement, full-original storage with head/tail inline preview, session-scoped `read_attachment`, and fork-safe reference tracking.
- **Local Model Auto-Discovery & Multi-Folder Projects** (`2fb4beb3`, `84f43836`):
  - Added concurrent probing for local model servers (Ollama, LM Studio, llama.cpp, vLLM) with one-click keyless presets and multi-folder project workspaces.
- **React + Vite Frontend & Self-Contained Desktop Packaging** (`78d77b04`):
  - Migrated `pilot-web` frontend to React + Vite + TypeScript and added JDK 25 `jlink` cross-platform release packaging (`scripts/package-desktop-release.mjs`).
- **Pilot Android Companion (`0.2.7-preview`)**:
  - Delivered encrypted `iroh 1.1.0` QUIC pairing (`pilot/remote/2`), receipt lifecycle v3, QR scanning, network health switching, and API 26/35 Android instrumentation CI.

---

## [2026-10] — Core Runtime Foundation

### Added
- **Initial Runtime & Agent Loop** (`46dc4c84`, `9181ed7e`, `9ece12e6`, `be6e9903`, `6c0763fd`):
  - Built event-sourced session service, SQLite persistence, model clients, read/write/command tools, symlink-safe workspace path validation (`2f3e0b4d`), runtime permission switching, and three-column IDE workbench.
- **Long-Task Infrastructure** (`a4d48ece`, `c9cd664f`, `8f2e49e5`, `8240fc97`):
  - Added 4-layer budget-based context compaction, `MEMORY.md` + `remember` tool, plan tracking, custom subagent profiles, usage aggregation (`/api/usage`), and `/review` read-only review mode (`26a5fcc0`).
- **Browser Automation & Live Takeover** (`108a06ac`, `f61ce36c`, `759103c6`, `17f7c5a1`):
  - Added isolated Playwright browser subagent, live mirror SSE panel, and user Take Control / Pause / Resume preemption.
