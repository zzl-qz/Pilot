<div align="center">

<img src="docs-public/images/pilot-icon.png" width="92" height="92" alt="Pilot app icon">

# Pilot

**A Local-First, Verifiable Coding & Task Execution Agent**

Read repositories, edit files atomically, run commands inside OS-level sandboxes, automate browsers with live human takeover, and produce auditable completion bundles—all locally on your machine.

<p>
  <a href="https://github.com/zzl-qz/Pilot/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/zzl-qz/Pilot/actions/workflows/ci.yml/badge.svg?branch=master"></a>
  <img alt="Java 25" src="https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white">
  <img alt="Spring Boot 4.0.9" src="https://img.shields.io/badge/Spring%20Boot-4.0.9-brightgreen?logo=springboot&logoColor=white">
  <img alt="React 19 + Tauri v2" src="https://img.shields.io/badge/UI-React%2019%20%7C%20Tauri%20v2-0ea5e9">
  <img alt="Multi-SWE-bench" src="https://img.shields.io/badge/Multi--SWE--bench--flash-60.0%25%20(Java%2075.0%25)-2563eb">
  <img alt="License" src="https://img.shields.io/badge/License-Apache--2.0-blue">
  <img alt="Status" src="https://img.shields.io/badge/Status-Development%20Preview-yellow">
</p>

<p>
  <strong>English</strong> · <a href="README.zh-CN.md">简体中文</a> ·
  <a href="docs-public/README.md">Docs</a> ·
  <a href="docs-public/getting-started.md">Quick Start</a> ·
  <a href="docs-public/architecture.md">Architecture</a> ·
  <a href="docs-public/benchmarks.md">Benchmarks</a> ·
  <a href="docs-public/security.md">Security</a> ·
  <a href="CHANGELOG.md">Changelog</a>
</p>

</div>

---

> **Development Preview**: Pilot is designed for supervised local engineering and automated verification. macOS (**Seatbelt**) and Linux (**bubblewrap**) enforce OS-level filesystem sandboxing for workspace commands by default, and Windows supports an auto-discovered restricted-token runner. Local sandboxes are defense-in-depth, not multi-tenant VM isolation. See [Security & Privacy](docs-public/security.md) and [Scope & Boundaries](docs-public/scope.md).

## Showcase

<p align="center">
  <img src="docs-public/images/pilot-work-product-desktop.png" alt="Pilot Dark Desktop Workbench and Verified Work Products" width="100%">
  <br>
  <em>Dark desktop workbench: project sidebar with single-row status rings &amp; timestamps, edited-file summary, verified evidence bar, and Work Products markdown preview.</em>
</p>

<p align="center">
  <img src="docs-public/images/pilot-workbench-light-desktop.png" alt="Pilot Light Theme Desktop Workbench" width="49%">
  <img src="docs-public/images/pilot-inbox-desktop.png" alt="Pilot Sidebar Status Rings and Live Diff Approval Dock" width="49%">
  <br>
  <em>Left: Light theme workbench with streaming tables, code CopyButton, and sandbox status bar. Right: Antigravity/Codex-style status rings, approval capsules, and inline unified-diff Approval Dock.</em>
</p>

<p align="center">
  <img src="docs-public/images/pilot-result-detail-desktop.png" alt="Pilot Completion Capsule and File Diff Inspector" width="49%">
  <img src="docs-public/images/pilot-skills-composer-desktop.png" alt="Pilot Composer Slash Command and /ego-browser Skill Picker" width="49%">
  <br>
  <em>Left: Completion capsule, verification checks, and Changes diff inspector. Right: Composer slash-command picker highlighting <code>/ego-browser</code>, installed skills, <code>/boost</code> mode, and draft attachments.</em>
</p>

<p align="center">
  <img src="docs-public/images/pilot-browser-ego-desktop.png" alt="Pilot Browser Settings with Ego Lite Bridge Engine Active" width="49%">
  <img src="docs-public/images/pilot-schedules-automation-desktop.png" alt="Pilot Schedules and Recurring Automation Workbench" width="49%">
  <br>
  <em>Left: Hot-switchable 3-engine Browser Settings (Stealth Playwright, Chrome CDP, Ego Lite bridge). Right: Scheduled tasks workbench with worktree isolation and per-task model/effort controls.</em>
</p>

<details>
<summary>Mobile responsive Result Inbox views (Dark &amp; Light, 390×844 @2x)</summary>
<p align="center">
  <img src="docs-public/images/pilot-result-detail-mobile.png" alt="Mobile Dark Theme Result Inbox Detail" width="32%">
  <img src="docs-public/images/pilot-result-detail-light-mobile.png" alt="Mobile Light Theme Result Inbox Detail" width="32%">
</p>
</details>

<sub>*UI screenshots are captured directly from the live React 19 <code>pilot-web</code> frontend using sanitized demo workspaces (<code>acme-api</code>, <code>checkout-web</code>) and mock API fixtures; they show the real Dec 2026 workbench with zero personal data or live model credentials.*</sub>

---

## Key Capabilities

Most coding agents stop at *"Done!"*—leaving you unsure which files changed, whether tests actually ran after the final edit, or what happens if the server restarts mid-run. Pilot builds **verification, isolation, durability, and extensibility** directly into the runtime:

- **Verifiable Execution Harness & Codex-Parity Coding Engine**: Slimmed core tool surface (`13` core tools with `manage_service` promoted for multi-module Maven/Docker boot), deterministic multi-module `RepoMap` (`<700` tokens) + `PreFlightLocator` (`0–7 ms`) + `<30 ms` structural symbol/route navigation with live LSP preference, atomic multi-file `edit_file(files=[...])` backed by SHA-256 `EditTransaction` + 6-language in-process `FastSyntaxDiagnostics`, `ToolOutputSpillover` + stable `prompt_cache_key` (OpenAI/GPT-6/compatible relays) + 4-layer cache-safe compaction, `BuildTestFailureDigest` + `TestFailureClassifier` (port/service collision vs. regression) + `CompletionVerificationChecklist`, and message-level read-only `/plan` vs. `act` (`Shift+Tab`). Editing any file after a check automatically marks stale verification evidence `STALE`.
- **Durable Event-Sourced Runtime**: Powered by **Java 25 + Spring Boot 4.0.9 + SQLite (WAL)**. Every run state transition persists as a monotonic event before broadcast, supporting **Protocol v3** Assistant Message Blocks (`protocol=3`, backward-compatible with `v2`), lossless SSE cursor replay, `SIGKILL` crash recovery with restart lease-race hardening and zero replayed tool side effects (**8/8** recovery smoke assertions passing + 104-point Local Agent Reliability audit), submission receipts, and automatic backup-model failover.
- **Defense-in-Depth Local Safety**: Three-tier Global/Project/Session sandbox modes (**Read-Only** / **Workspace-Write** / **Full Access**) backed by **Seatbelt (macOS)** and **bubblewrap (Linux)** with PTY device passthrough, plus a **Windows fail-closed restricted-token runner** (`~37s → ~0.5s` repeat runs via shared cache SID); OS-sandbox-aware `CurlCommandPolicy` (loopback `curl` cookie-jar/debug freedom with strict SSRF `-L`/proxy/`@file` red-team blocks) and read-only filter pipe ergonomics; `PathValidator` symlink escape checks; `CommandRiskGuard` hard redlines; unified `SecretScrubber` redaction; and **SHA-256 MCP configuration & tool-definition pinning** against rug-pull attacks.
- **Browser Automation, Turbo Batch & Ego Lite Routing**: Isolated Playwright `browser_agent` (no workspace file/shell/`evaluate` access) with 1–12 step deterministic `BrowserBatchExecutor` chains (fail-fast masked traces + explicit screenshot path surfacing), nested `iframe`/Shadow DOM traversal, host-side save attribution, payment-page handoff, instant **Take Control / Stop** preemption, and `.replay.json` recordings—plus built-in **`/ego-browser` (Ego Lite)** per-turn routing (`BrowserRuntime.forEgoSession()`, `releaseTurnControl`) and hot-switchable 3-engine Browser Settings (`Stealth` / `Chrome CDP` / `Ego Lite`).
- **Skills, Rules, Headless CLI & Extensibility**: **25 built-in skills** (`pilot-core/src/main/resources/skills/`), `AGENTS.md` + subdirectory rules, and automatic discovery of external compatible skill directories (`~/.agents/skills`, `~/.agent/skills`, `~/.claude/skills`, `~/.cursor/skills`) with `/<name>` fallback invocation; **Headless CLI (`exec / -p`)** and **ACP execution bridge**; out-of-process stdio JSON-RPC 2.0 plugins (`examples/plugins/`); and single-source OpenAPI / JSON Schema / TypeScript / Python SDK generation (`scripts/gen-schema.mjs`).
- **Multi-Agent, Schedules, Doro Workbench & Checkpoints**: Parallel subagents (`dispatch` / `spawn`) with custom agent profiles and git worktree isolation, 5-field Cron recurring schedules with per-task model/effort, **Doro executable task workbench**, Shadow Git / pre-write checkpoints with transactional rollback, and structured completion capsules.
- **12-Provider Model Adaptation & Wave 4 Multi-Surface Workbench**: Unified `ModelAdapter` spanning **12 providers** (**OpenAI/Codex**, **Anthropic**, **Gemini**, **DeepSeek**, **Zhipu/Z.ai GLM** + **Qwen**, **Kimi**, **OpenRouter**, **Groq**, **Mistral**, **MiniMax**, **xAI Grok**) with transient stream-relay auto-retry plus keyless local auto-discovery (**Ollama**, **LM Studio**, **llama.cpp**, **vLLM**). Wave 4 `APPROVE` **Web UI** (pure neutral dark + light themes, 60fps streaming, Antigravity/Codex single-row sidebar status rings, inline composer skill/mode chips, Generative UI HTML/SVG sandbox cards, inline Plan annotations, `CopyButton`, split-pane IDE), **Tauri v2 native desktop host** (`pilot-desktop-tauri`), and optional **Android companion** (`0.2.7-preview`, encrypted QUIC via `iroh 1.1.0`).

---

## Architecture

```mermaid
flowchart LR
    UI["Web / Tauri v2 / Android<br/>SSE protocol=3 (v2 compat) · Diff Review · Take Control"] <-->|"REST + JSON-RPC + SSE"| Server["pilot-server (Spring Boot 4.0.9)<br/>SQLite WAL · Recovery · Schedules · ValidationLedger"]
    Server <--> Core["pilot-core (Java 25, Framework-Free)<br/>AgentLoop · ContextBudget · 12-Provider Adapter · 25 Skills"]
    Core --> Kit["pilot-kit (Shared Base)<br/>Wire Adapters · SchemaGen · PluginHost · Checks"]
    Core --> Exec["Sandbox & Safety<br/>Seatbelt · bubblewrap · Windows Runner · PathValidator"]
    Core --> Ext["Extensions & Browser<br/>MCP (SHA-256 Pinned) · Playwright · Ego Lite Bridge · ACP"]
```

### Repository Modules

| Module | Stack | Responsibility | Guide |
| --- | --- | --- | --- |
| [`pilot-kit/`](pilot-kit/README.md) | Java 25 | Shared zero-Spring foundation: wire protocol adapters, JSON-RPC dispatcher, typed tool binding, schema generator helpers, out-of-process `PluginHost`, `Checks`/`Copies` | [Module README](pilot-kit/README.md) |
| [`pilot-core/`](pilot-core/README.md) | Java 25 | Framework-free agent engine: `AgentLoop`, 4-tier context compaction, tools, `OsSandbox`, `CodeIndex`/`CodeGraph`, MCP trust, verification gates, 25 built-in skills | [Module README](pilot-core/README.md) |
| [`pilot-native/`](pilot-native/README.md) | Rust (JDK 25 FFM) | Optional native acceleration layer: Tree-sitter AST, parallel search, OS file watch, Git/Diff, tiktoken/BM25, Shell AST, SIMD image, PTY/ConPTY & macOS Seatbelt | [Module README](pilot-native/README.md) |
| [`pilot-server/`](pilot-server/README.md) | Spring Boot 4.0.9 | Runtime host: domain-grouped REST/SSE/JSON-RPC APIs, SQLite WAL persistence, crash recovery, multi-agent coordinator, scheduler, mobile bridge supervision | [Module README](pilot-server/README.md) |
| [`pilot-web/`](pilot-web/README.md) | React 19, TS 6, Vite 6 | Workbench UI (`pilot-web/frontend/`): modular Zustand/Immer store, CodeMirror 6 inline IDE, split-pane review, browser mirror, Playwright regression suites | [Module README](pilot-web/README.md) |
| [`pilot-desktop-tauri/`](pilot-desktop-tauri/README.md) | Tauri v2 + Rust | Native desktop host: least-privilege IPC security boundary, system tray, floating approval alerts, clipboard file bridge, `jlink` self-contained release packaging | [Module README](pilot-desktop-tauri/README.md) · [Packaging](scripts/package-desktop-release.mjs) |
| [`pilot-mobile/`](pilot-mobile/README.md) | Kotlin 2.2, Gradle 8.11.1, Android | Optional Android companion (`0.2.7-preview`, API 26–35) & JVM/iroh `1.1.0` QUIC connection bridge for remote task monitoring and approval | [Module README](pilot-mobile/README.md) |
| [`sdk/`](sdk/README.md) | TypeScript & Python | Auto-generated JSON-RPC 2.0 clients (`sdk/ts/`, `sdk/python/`) synced from Java sources alongside `schema/openapi.json` and `schema/events.schema.json` | [SDK README](sdk/README.md) |
| [`examples/`](examples/README.md) | Node.js & Python | Runnable stdio JSON-RPC 2.0 plugin examples (`hello-ts`, `hello-py`) demonstrating hot-loadable custom tools | [Examples README](examples/README.md) |

See [docs-public/architecture.md](docs-public/architecture.md) for sequence diagrams, state machines, and runtime invariants.

---

## Quick Start

### 1. Clone & Launch

```sh
git clone https://github.com/zzl-qz/Pilot.git
cd Pilot
```

**macOS / Linux:**

```sh
bash start.sh
```

**Windows (PowerShell / Command Prompt):**

```powershell
.\start.cmd
```

> **Windows Note**: Do not run `start.sh` inside Windows Git Bash; use `.\start.cmd` or `scripts\start.ps1` from PowerShell.

On first launch, Pilot automatically provisions pinned private copies of **Temurin JDK 25** and **Node.js 22** into `.pilot/bootstrap` (without modifying your system `JAVA_HOME` or `PATH`), builds and verifies the server, and serves the workbench at **`http://127.0.0.1:9999`** (launching the Tauri v2 desktop window when available). To prepare the environment without starting the server, set `PILOT_START_CHECK_ONLY=true`.

### 2. Configure a Model & Try Safely

Start inside a disposable test repository with `ASK` or `READ_ONLY` mode (or toggle read-only `/plan` via `Shift+Tab`). You can explore immediately with **Mock mode** (no API key), auto-detect local models (**Ollama / LM Studio / llama.cpp / vLLM**), or pass a live model endpoint:

**macOS / Linux:**

```sh
PILOT_MODEL_API_KEY="your-api-key" \
PILOT_MODEL_ENDPOINT="https://api.openai.com/v1/chat/completions" \
PILOT_MODEL_MODEL="gpt-4o-mini" \
PILOT_WORKSPACE="/path/to/test-repo" \
bash start.sh
```

**Windows (PowerShell):**

```powershell
$env:PILOT_MODEL_API_KEY = "your-api-key"
$env:PILOT_MODEL_ENDPOINT = "https://api.openai.com/v1/chat/completions"
$env:PILOT_MODEL_MODEL = "gpt-4o-mini"
$env:PILOT_WORKSPACE = "C:\path\to\test-repo"
.\start.cmd
```

Never commit API keys; store local overrides in gitignored `pilot-server/src/main/resources/application-local.yaml` or via environment variables. See [Getting Started](docs-public/getting-started.md) and [Configuration Reference](docs-public/configuration.md).

---

## Benchmarks & Verification

### Dec 2026 Runtime, Visual QA & Protocol Verification

All recent engineering waves are backed by tracked evaluation reports under [`evaluation/`](evaluation/V2_FINAL_FLASH_2026-12-08.md) and [`docs-public/benchmarks.md`](docs-public/benchmarks.md):

| Evaluation Suite (Dec 2026) | Key Measured Outcomes | Tracked Report |
| --- | --- | --- |
| **Flash V0 → V2 Kernel & KV Cache** (Dec 7–8, `deepseek-flash`, 6 tasks) | External Pass@1 **100% (6/6)** held (`0%` closing false negatives); Turn-1 overhead **-51.8%** (`17,446 → 8,412`); hot Turn-1 KV hit **0.0% → 94.14%**; prefix breaks **33.3% → 0.0%**; uncached input **-78.1%**; Wall P95 **18.4s → 15.2s (-17.1%)** | [V2 Final Flash](evaluation/V2_FINAL_FLASH_2026-12-08.md) |
| **Wave 4 Design System & Visual QA** (Dec 8, 36 Chromium + Electron scenarios) | **VERDICT: APPROVE** — DOM overlaps **6 → 0**, WCAG 2.1 AA contrast failures **19 → 0**, **60fps** streaming (`P99 16.8ms`, 0 frames > 33.3ms), main CSS gzip **-9.7%**, visual score **8.0 → 9.3/10** | [Wave 4 Visual QA](evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md) |
| **Local Context & Extractive Compaction** (Dec 12, 12 paired runs/side + build gate) | Paired A/B within-budget full pass **10/12 → 11/12**, uncached input **-13.7%** (`93.96%` KV hit); integrated gate: **3,665** Maven + **917** Web + **343** Node tests PASS (0 failed) | [Local Context Trials](evaluation/LOCAL_CONTEXT_2026-12-12.md) |
| **12-Provider Model Adaptation & Replay** (Dec 12, 94-req / 81-tool loopback) | Missing required historical reasoning **58 → 0**, provider parameter mismatches **73 → 0**, `ModelAdapterTest` **56/56 PASS** across 12 adapted providers | [Model Adaptation](evaluation/MODEL_ADAPTATION_2026-12-12.md) |
| **Local Agent 104-Point Reliability Audit** (Dec 12, 13 groups A–M) | 19 directly verified / 75 partially covered / 10 pending; host-side browser save attribution, restart lease-race hardening, and 25 MiB log-writer hotspot **>45.22s → 4.44s–5.65s** | [Local Agent Quality](evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md) |

### Multi-SWE-bench-flash Interleaved A/B Baseline (Nov 27)

Pilot is also evaluated on an official stratified 40-task split of **[ByteDance-Seed/Multi-SWE-bench-flash](https://huggingface.co/datasets/ByteDance-Seed/Multi-SWE-bench-flash)** (20 Java + 20 TypeScript across 7 open-source repositories; **40/40 golden-patch preflight verified**). Runs execute in ephemeral sanitized Docker containers (`/home/*.patch` and `*run.sh` stripped, git history collapsed to a single `baseline` commit, **0/104 anti-cheat violations**) with upstream `multi_swe_bench` grading (`--workers 1`).

**Controlled Vertical A/B** — identical model (`gpt-6.1-sol`) and endpoint, strictly interleaved (`--interleave`) comparing baseline `v0-0caa2257` vs. `v1-9b862d35`:

| Metric | `v0-0caa2257` (Before) | `v1-9b862d35` (After) | Delta |
| --- | ---: | ---: | ---: |
| **Official `pass@1`** (95% Wilson CI) | **50.0%** (20/40) | **60.0%** (24/40) | **+10.0 pp** |
| **Strict `COMPLETED & Pass`** (95% CI) | **45.0%** (18/40) | **57.5%** (23/40) | **+12.5 pp** |
| — **Java Subset** (20 tasks: Jackson, Gson, Jib) | 50.0% (10/20) | **75.0%** (15/20) | **+25.0 pp (5W / 0L)** |
| **Avg Requests Before First Edit** | 9.87 | **5.85** | **-40.7%** |
| **Avg Model Requests / Task** | 29.0 | **23.1** | **-20.3%** |
| **Repeat Consistency** (`v1`, 12 tasks × `k=3`) | — | **`avg@3 55.6%` / `pass^3 50.0%`** | **11/12 zero-variance** |
| **Crash & SSE Recovery Smoke** (0-token) | — | **8 / 8 assertions passed** | Zero side-effect replay |

> **Transparent Scope**: Every benchmark above measures controlled paired harness/engineering deltas rather than cross-model leaderboard claims (Multi-SWE-bench 40-task exact McNemar `p = 0.289`, Java 20-task `p = 0.0625`; Flash V0→V2 uses `--repeat 1` fast architectural A/B; Wave 4 Chromium/Electron pixel checks verified on macOS arm64; newly adapted Chat providers verified via adapter/wire/loopback tests). Full methodology and reproduction scripts live in [docs-public/benchmarks.md](docs-public/benchmarks.md) and [evaluation/multi-swe-bench/README.md](evaluation/multi-swe-bench/README.md).

---

## Documentation Portal

Browse the full bilingual public documentation hub at **[docs-public/README.md](docs-public/README.md)** (English) or **[docs-public/zh-CN/README.md](docs-public/zh-CN/README.md)** (简体中文):

| Area | Guides |
| --- | --- |
| **Getting Started & Usage** | [Getting Started](docs-public/getting-started.md) · [User Guide](docs-public/user-guide.md) · [Configuration Reference](docs-public/configuration.md) · [Troubleshooting](docs-public/troubleshooting.md) · [Glossary](docs-public/glossary.md) |
| **Capabilities & Extensibility** | [Skills & Rules](docs-public/skills-and-rules.md) · [Browser Automation & Ego Lite](docs-public/browser-automation.md) · [API & SDK Reference](docs-public/api-and-sdk.md) · [Plugin Contracts](docs-public/plugin-contracts.md) |
| **Architecture & Operations** | [Architecture](docs-public/architecture.md) · [Deployment & Operations](docs-public/deployment-and-operations.md) · [Reliability](docs-public/reliability.md) · [Source Environment Provisioning](SOURCE_ENVIRONMENT.md) |
| **Security & Isolation** | [Security & Privacy](docs-public/security.md) · [MCP Trust Model](docs-public/design-mcp-trust.md) · [Windows Sandbox](docs-public/windows-sandbox.md) · [Scope & Boundaries](docs-public/scope.md) · [Security Policy](SECURITY.md) |
| **Verification & Benchmarks** | [Benchmarks](docs-public/benchmarks.md) · [Verification Approach](docs-public/verification-approach.md) · [Completion Bundles](docs-public/completion-capsule.md) · [Index Evaluation](docs-public/index-evaluation.md) · [Improvement Status](docs-public/improvement-status.md) · [Roadmap](docs-public/roadmap.md) |
| **Mobile Companion** | [Android Companion & Bridge](pilot-mobile/README.md) · [Mobile Approval Demo](docs-public/mobile-approval-demo.md) · [Mobile Latency Measurement](docs-public/mobile-latency-measurement.md) |
| **Engineering & Governance** | [Onboarding Map](ONBOARDING.md) · [Technical Guide](PROJECT_TECHNICAL_GUIDE.md) · [Architecture Decisions](ARCHITECTURE_DECISIONS.md) · [Code Standards](CODE_STANDARDS.md) · [Contributing](CONTRIBUTING.md) · [Changelog](CHANGELOG.md) |

---

## Development & Verification

Full cross-platform CI runs on Linux, Windows, and macOS ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)). Run local checks from the repository root:

```sh
# Fast cross-platform check (doc links, quality sync, frontend check/unit, desktop tests, backend compile + Spotless)
node scripts/dev-verify.mjs --quick

# Full local verification (docs + frontend + desktop + full Maven verify)
node scripts/dev-verify.mjs --all

# Individual verification commands
sh mvnw -B -ntp verify                       # Full Maven build & tests (macOS / Linux)
.\mvnw.cmd -B -ntp verify                    # Full Maven build & tests (Windows)
node scripts/check-doc-links.mjs             # Validate repository markdown links
node scripts/quality-gate.mjs --base HEAD~1  # Changed-lines code quality gate
node scripts/gen-schema.mjs --check          # Verify generated schemas & SDKs are in sync
```

See [ONBOARDING.md](ONBOARDING.md) and [CONTRIBUTING.md](CONTRIBUTING.md) for module-specific test suites and cross-platform verification guidelines.

---

## Security, Support & Community

- **Security**: Never post secrets, tokens, or exploitable vulnerability details in public issues. Follow [SECURITY.md](SECURITY.md).
- **Support**: For troubleshooting, diagnostics export (`Settings → Diagnostics`), and issue filing guidance, see [SUPPORT.md](SUPPORT.md).
- **Contributing**: Pull requests, bug reports, and documentation improvements are welcome—read [CONTRIBUTING.md](CONTRIBUTING.md) and our [Code of Conduct](CODE_OF_CONDUCT.md).
- **Changelog**: Track notable milestones and architecture changes in [CHANGELOG.md](CHANGELOG.md).

## License

Pilot's original source code and documentation are licensed under the [Apache License 2.0](LICENSE). Third-party components retain their respective licenses.
