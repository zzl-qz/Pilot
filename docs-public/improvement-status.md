# Engineering Maturity & Improvement Status

[English](improvement-status.md) | [简体中文](zh-CN/improvement-status.md)

> Last updated: 2026-12-17

This engineering status ledger tracks Pilot's maturity across **Execution Kernel & Context Efficiency → Verification & Durability → Security & Sandboxing → Multi-Provider Adaptation → Design System & Workbench UX → Extensibility**, pairing each completed capability with concrete automated tests or empirical measurements as of **December 2026**.

---

## 1. Completed & Verified Capabilities (Dec 2026)

### A. Execution Kernel, Prompt Cache & Model Adaptation

| Capability | Current Status | Verification Evidence |
| --- | --- | --- |
| **Turn-1 Static Overhead & KV-Cache Discipline** | Deferred tool pruning, frozen initial plan snapshot, and strictly append-only prefix history cut Turn-1 static overhead by **-51.8%** (`17,446 → 8,412`), raised hot cross-session Turn-1 KV hits from **0.0% → 94.14%**, cut uncached input by **-78.1%**, and eliminated non-first-turn prefix breaks (**33.3% → 0.0%**). | [V0](../evaluation/V0_BASELINE_FLASH_2026-12-07.md) · [V1](../evaluation/V1_COMPARE_FLASH_2026-12-08.md) · [V2](../evaluation/V2_FINAL_FLASH_2026-12-08.md) |
| **Automatic Local Extractive Compaction** | Eliminates separate-model compaction cache cliffs (`3.81%` KV hit in telemetry) by performing keyless local extractive compaction automatically for DeepSeek Flash/V4 (and on demand for other models), cutting uncached input **-13.7%** in paired A/B (`10/12 → 11/12` full pass). | [LOCAL_CONTEXT_2026-12-12.md](../evaluation/LOCAL_CONTEXT_2026-12-12.md) · [TRIALS.json](../evaluation/LOCAL_CONTEXT_TRIALS_2026-12-12.json) |
| **Unified 12-Provider `ModelAdapter` & Protocol Replay** | Covers OpenAI/Codex, Anthropic, Gemini, DeepSeek, Zhipu/Z.ai GLM (incl. Coding Plan), plus Qwen, Kimi, OpenRouter, Groq, Mistral, MiniMax, and xAI Grok with per-endpoint 400/422 optional-field rejection caching (128-entry / 30-min TTL). | `ModelAdapterTest` (**56/56 PASS**), [`verify-model-continuity.mjs`](../scripts/verify-model-continuity.mjs) (**58 → 0** missing reasoning, **73 → 0** param mismatches), [MODEL_ADAPTATION](../evaluation/MODEL_ADAPTATION_2026-12-12.md) |
| **Fast Localization, Diagnostics & Safe File Rewrites** | `PreFlightLocator` (`0–7 ms`, **19/19** hit rate, incl. Chinese UI copy → i18n lookup), `InlineCodeDiagnostics` (`6–32 ms`, 0 errors), LSP 3.17 single `LspPool`, dedicated `write_file` tool, and unique `old_string` edits without redundant full re-reads. | `PreFlightLocatorTest`, `CodeIndexScaleTest`, [Code Index Evaluation](index-evaluation.md) |
| **Codex-Parity Coding Engine, Spillover & Atomic Multi-File Edit** | Extended `prompt_cache_key` to GPT-5.6/GPT-6 & OpenAI-compatible relays with `ToolOutputSpillover` and transient stream-relay auto-retry; upgraded `edit_file(files=[...])` with SHA-256 `EditTransaction`, `start_line` disambiguation, and 6-language in-process `FastSyntaxDiagnostics`; wired cache-stable multi-module `RepoMap` (`<700` tokens) + `<30 ms` structural symbol/route navigation with live LSP preference; liberated loopback `curl` & read-only filter pipes (`CurlCommandPolicy`, `DedicatedToolGuard`) + `BuildTestFailureDigest`. | [CODEX_PARITY_BENCHMARK](../evaluation/CODEX_PARITY_BENCHMARK_2026-12-17.md) (**5/5 PASS, 33/33 checks** on `gpt-6-sol`), `PromptPrefixByteStabilityTest`, `EditFileAtomicBatchAndLineHintTest`, `MultiModuleRepoMapAndSymbolNavTest`, `BuildTestFailureDigestTest` |
| **Assistant Message Block Model v3 (`protocol=3`)** | Typed `assistant.block` / `assistant.block.preview` streaming with block-level search & bookmarks (backward-compatible with v2) and standard `event:heartbeat` SSE frames preventing 45s false disconnect timeouts. | `pilot-server` & `pilot-web` SSE/reducer test suites |

### B. Verification, Durability & Performance Hardening

| Capability | Current Status | Verification Evidence |
| --- | --- | --- |
| **Integrated Cross-Module Build Gate** | Full verification baseline updated at `59ccac02` with zero test failures across Java reactor, regex-safety architecture guards, quality gates, and generated schemas/SDKs. | Maven Java reactor (**4,153 tests verified**: `pilot-kit` 23, `pilot-core` 2,268, `pilot-server` 1,862), `RegexSafetyArchitectureTest`, `PackageDependencyTest`, `scripts/quality-gate.mjs` (0 new violations), `scripts/dev-verify.mjs`, `scripts/gen-schema.mjs --check` |
| **104-Point Local Agent Reliability Audit** | 13 regression groups (A–M) tracked with explicit evidence tiers (**19 directly verified / 75 partially covered / 10 pending**), closing host-side browser save attribution, restart lease races, and the 25 MiB log-writer hotspot (**>45.22s → 4.44s–5.65s**). | [LOCAL_AGENT_QUALITY](../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md) · [CHECKLIST](../evaluation/LOCAL_AGENT_CHECKLIST_2026-12-12.md) · [Reliability](reliability.md) |
| **Persistence, Restart Continuity & Hard-Kill Safety** | Gap-free monotonic SQLite WAL sequences across restarts, restart recovery before accepting new requests, real process-level `SIGKILL` tests for command owners and mid-merge worktrees without signaling stale PIDs, and read-only soak baseline (**29,481 reqs / 0 errors**, `p99 = 5 ms`). | `ServerDurabilitySoakTest`, `InterruptedRunRecoveryTest`, `TaskControlRecoveryTest`, `SubagentRecoveryTest`, `GitWorktreesRecoveryTest`, `CommandTaskManagerHardKillTest`, `GitWorktreesMergeCrashTest`, `recovery-smoke.mjs` (**8/8**) |
| **Closing Discipline & Multi-Ecosystem Verification** | Eliminated redundant post-green checks (**6/9 → 0/11**), verified missing-linter soft-pass (`COMPLETED` + sanitized `> [!NOTE]`), isolated non-Maven commands from stale Surefire XML, and enforced host-side browser evidence attribution. | **116/116** harness unit tests, [V2 Final Report](../evaluation/V2_FINAL_FLASH_2026-12-08.md), [Verification Approach](verification-approach.md) |
| **Workspace Code Index** | Synthetic 300-file scale suite + real-repo **2,839-file** baseline (`36–55 µs` warm lookups; duplicate `AgentLoop` definitions **22 → 6**) after excluding `.pilot-eval` and `.pilot-maintenance`. | `CodeIndexScaleTest`, `CodeIndexAndGraphTest`, [Code Index Evaluation](index-evaluation.md) |

### C. Security, Sandboxing, Browser & Workbench UX

| Capability | Current Status | Verification Evidence |
| --- | --- | --- |
| **3-Tier Fail-Closed OS Command Sandbox** | `READ_ONLY`, `WORKSPACE_WRITE`, and `FULL_ACCESS` across `SESSION > PROJECT > GLOBAL`; macOS Seatbelt & Linux bubblewrap PTY passthrough; Windows restricted-token runner fail-closed (`exit 127`, honest `partial` reporting) with shared-cache SID speedup (**~37s → ~0.5s**) and `--workdir` preservation. | `OsSandboxTest`, `PermissionSettingsTest`, `EffectivePermissionResolverTest`, `RunCommandToolTest`, [Windows Command Sandbox](windows-sandbox.md) |
| **Wave 4 Design System & Visual QA (`APPROVE`)** | Pure neutral dark theme (`\|B - R\| <= 4`), 60fps streaming (`P99 16.8 ms`), 0 DOM overlaps, 0 WCAG 2.1 AA contrast failures, main CSS gzip **-9.7%**, unified `SelectField` / `CopyButton` / loading buttons / hover-paused notifications, Generative UI HTML/SVG sandbox cards, inline Plan annotations, and custom wallpapers. | [`visual-director-audit.mjs`](../pilot-web/frontend/scripts/visual-director-audit.mjs) (36 scenarios, **9.3/10**), **44/44** guardrail tests, [WAVE4_VISUAL_QA_REPORT](../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md) |
| **Sidebar States, Composer Chips & Doro Workbench** | Antigravity/Codex single-row spinner + persistent right-aligned timestamps, compact approval/choice capsules, composer inline skill/mode chips, user message timestamps & click-outside collapse, and **Doro executable task workbench**. | `pilot-web` unit & UI smoke suites |
| **Ego Lite (`/ego-browser`) & 25 Built-In + External Skills** | Built-in `ego-browser` skill + per-turn `/ego-browser` routing (`BrowserRuntime.forEgoSession()`, `releaseTurnControl()`, auto `act` mode), 25 built-in skills, `~/.agents|~/.agent|~/.claude|~/.cursor/skills` discovery, and `/<name>` fallback. | `EgoBrowserBackendTest`, `BrowserModeTest`, `SkillCatalogTest`, `SkillServiceTest` |
| **Subagent Safety Caps & Redacted Diagnostics** | Hard runtime ceilings (depth **3**, steps **18**, spawns/run **6**, concurrent **4**), Headless CLI (`exec / -p`), ACP execution bridge, and live **Settings → Diagnostics** + recursive `SecretScrubber` export (`sanitized=true`). | `SubagentDualModeAndDepthTest`, `DiagnosticsExportControllerTest` |

---

## 2. Intentionally Deferred & Pending Validation Items

- **Physical Windows/Linux pixel QA & multi-OS physical sandbox sweeps**: Wave 4 Visual QA Chromium/Electron screenshots were verified physically on macOS arm64 (with Windows/Linux safe-area CSS and scripts statically verified); macOS Seatbelt and Linux bubblewrap argument matrices run in unit tests and platform CI rather than cross-OS from a single host.
- **Live commercial account trials for 7 newly adapted Chat providers**: Qwen, Kimi, OpenRouter, Groq, Mistral, MiniMax, and xAI Grok are verified through `ModelAdapterTest` (56/56) and loopback replay; live cloud-account soak tests remain out of repo CI scope.
- **Native signed installers, auto-update & crash-journal merge rollback**: Self-contained `jlink` desktop bundles exist (`scripts/package-desktop-release.mjs`), while OS-signed installers, auto-update, and automatic mid-merge worktree rollback are deferred until explicit distribution and crash-journal phases.
- **Persistent on-disk symbol index / `mtime` fast path**: Full-tree incremental hashing takes ~2.2s for 2,839 files; persistent indexing is deferred until larger monorepo workloads require sub-second refreshes.

---

## 3. Reproducing Verification Locally

For a unified cross-module run, use Pilot's single entry point:

```sh
node scripts/dev-verify.mjs --quick   # Fast docs + frontend + unit check
node scripts/dev-verify.mjs --all     # Full cross-module verification
```

Targeted durability, sandbox, continuity, and soak checks:

**macOS / Linux:**

```sh
./mvnw -o -pl pilot-core -am -Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest,ModelAdapterTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

./mvnw -o -pl pilot-server -am \
  -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

node scripts/verify-model-continuity.mjs
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

**Windows (PowerShell):**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest,ModelAdapterTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

.\mvnw.cmd -o -pl pilot-server -am `
  "-Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

node scripts/verify-model-continuity.mjs
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

---

## Related Documentation

- [Benchmarks & Verification](benchmarks.md) — Dec 2026 Flash V0→V2, Wave 4 Visual QA, Local Context, Model Adaptation & Multi-SWE-bench reports
- [Roadmap & Maturity Matrix](roadmap.md) — Subsystem maturity overview and near-term priorities
- [Reliability: Persistence, Restart & Soak](reliability.md) — 104-point reliability audit, `SIGKILL` boundaries, and soak baseline
- [Windows Command Sandbox](windows-sandbox.md) — Windows restricted-token sandbox design & ACL repair
- [Code Index Evaluation](index-evaluation.md) — `CodeIndex`, `PreFlightLocator`, and LSP 3.17 benchmarks
