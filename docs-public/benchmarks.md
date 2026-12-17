# Benchmarks & Verification

[English](benchmarks.md) | [简体中文](zh-CN/benchmarks.md)

> Last updated: 2026-12-17  
> Reproducible suites & tracked reports: [Codex-Parity 5-Task Showdown (2026-12-17)](../evaluation/CODEX_PARITY_BENCHMARK_2026-12-17.md) · [Multi-SWE-bench Suite](../evaluation/multi-swe-bench/README.md) · [Flash V2 Final Report (2026-12-08)](../evaluation/V2_FINAL_FLASH_2026-12-08.md) · [Wave 4 Visual QA (2026-12-08)](../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md) · [Local Context Trials (2026-12-12)](../evaluation/LOCAL_CONTEXT_2026-12-12.md) · [Model Adaptation Audit (2026-12-12)](../evaluation/MODEL_ADAPTATION_2026-12-12.md)

Pilot evaluates coding capability, prompt-cache efficiency, frontend visual polish, protocol continuity, and runtime reliability using **reproducible, externally verified benchmark suites** rather than cherry-picked demos. Every metric below is tied to a specific commit, fixed model/config, and documented boundary.

---

## 1. December 2026 Evaluation Summary

| Evaluation Suite | Date | Scope & Method | Headline Verified Outcome | Tracked Report |
| --- | --- | --- | --- | --- |
| **Codex-Parity 5-Task Production Showdown** | 2026-12-17 | Fixed `gpt-6-sol` (`6434ec5a → 54184f2d → 65c470b8 / 59ccac02`) vs. `codex-cli 0.147.0` across multi-module Maven boot, full-stack UI click, 8-file refactor, spec clarification, and shell/curl debug | **5/5 PASS (33/33 checks)**; `rover-fullstack` **483s timeout / 38.9% cache → 288.3s PASS / 78.5% cache**; `rover-boot` **9 → 0 approvals**, reqs **-62%**, tokens **-75%**; outperformed `codex-cli` on B3 (`7/7` vs. `6/7`) & B5 (`6/6` vs. `4/6`); reactor **4,153 Java tests** verified | [CODEX_PARITY_BENCHMARK](../evaluation/CODEX_PARITY_BENCHMARK_2026-12-17.md) |
| **Flash V0 → V1 → V2 Kernel & KV-Cache A/B** | 2026-12-07 – 12-08 | Fixed `deepseek-flash` / `AUTO` (`modelConfigHash fd14de63...`); external deterministic tests | **100% (6/6) Pass@1** held; Turn-1 static overhead **-51.8%** (`17,446 → 8,412`); hot cross-session Turn-1 KV hit **0.0% → 94.14%**; uncached input **-78.1%**; prefix breaks **33.3% → 0.0%** | [V0](../evaluation/V0_BASELINE_FLASH_2026-12-07.md) · [V1](../evaluation/V1_COMPARE_FLASH_2026-12-08.md) · [V2](../evaluation/V2_FINAL_FLASH_2026-12-08.md) |
| **Wave 4 Visual QA & Design System Audit** | 2026-12-08 | 36 scenarios (34 Headless Chromium + 2 real Electron, 3 viewports, Light & Dark) | **VERDICT: APPROVE**; DOM overlaps **6 → 0**; WCAG 2.1 AA contrast failures **19 → 0**; 60fps streaming (`P99 16.8 ms`, 0 drops); main CSS gzip **-9.7%**; visual score **8.0 → 9.3 / 10** | [WAVE4_VISUAL_QA_REPORT](../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md) |
| **Local Context, DeepSeek KV & Build Gate** | 2026-12-12 | 1,270 real telemetry reqs + 10-turn `dsh` comparison + 24-run paired A/B + full repo gate | Append-only KV hit **98.06%**; automatic local extractive compaction cut uncached input **-13.7%** (`10/12 → 11/12` full pass); gate **3,665 Maven + 917 Web + 343 Node** tests PASS | [LOCAL_CONTEXT](../evaluation/LOCAL_CONTEXT_2026-12-12.md) · [TRIALS.json](../evaluation/LOCAL_CONTEXT_TRIALS_2026-12-12.json) |
| **Multi-Provider Model Adaptation & Continuity** | 2026-12-12 | 12-provider `ModelAdapter` + 8-session / 94-req / 81-tool loopback replay (`verify-model-continuity.mjs`) | Missing historical reasoning **58 → 0**; provider param mismatches **73 → 0**; `ModelAdapterTest` **56/56 PASS** | [MODEL_ADAPTATION](../evaluation/MODEL_ADAPTATION_2026-12-12.md) |
| **Local Agent 104-Point Reliability Audit** | 2026-12-12 | 13 regression groups (A–M), 104 checkpoints, live failure reproduction | **19 directly verified / 75 partially covered / 10 pending**; browser save attribution fixed; restart lease race closed; 25 MiB log-writer hotspot **>45.22s → 4.44s–5.65s** | [LOCAL_AGENT_QUALITY](../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md) · [CHECKLIST](../evaluation/LOCAL_AGENT_CHECKLIST_2026-12-12.md) |
| **Multi-SWE-bench-flash Comparative Baseline** | 2026-11-27 | 40 verified tasks (20 Java + 20 TS), Docker-isolated paired A/B (`gpt-6.1-sol`) + `k=3` | Official `pass@1` **50.0% → 60.0% (+10.0 pp)**; Java **50.0% → 75.0% (5W/0L)**; reqs before first edit **-40.7%**; `k=3` **11/12** zero-variance; **0/104** anti-cheat violations | [REPORT.md](../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/REPORT.md) |

---

## 2. Iterative Kernel & KV-Cache Benchmark (Flash V0 → V1 → V2, Dec 7–8)

To measure the impact of Pilot's December kernel architecture upgrades—deferred tool pruning, static prompt stabilization, `PreFlightLocator`, `InlineCodeDiagnostics`, and `LintGate` closing discipline—Pilot ran a controlled three-stage progression on a fixed `deepseek-flash` / `AUTO` configuration (`modelConfigHash: fd14de63...`) across commits `V0 (6d84b1e8)`, `V1 (de9eb2ff)`, and `V2 (4fd8c427)`. Every task is graded externally after restoring the original test suite.

### Main Baseline (6 Tasks × 1 Run)

| Metric | V0 (`6d84b1e8`) | V1 (`de9eb2ff`) | V2 (`4fd8c427`) | V2 vs. V0 |
| --- | ---: | ---: | ---: | ---: |
| **External Pass@1 / E2E / Closing Accuracy** | 100% (6/6) | 100% (6/6) | **100% (6/6)** | Held (0% false negatives) |
| **Turn-1 Static Input Overhead (`MODEL#1` avg)** | 17,446 | 10,057 | **8,412** *(8,319–8,451)* | **-51.8%** (`tools` -62.7%, `system` -40.9%) |
| **Cross-Session Turn-1 KV Cache Hit (All / Hot Tasks 2–6)** | 0.0% / 0.0% | 78.49% / 94.01% | **78.87% / 94.14%** | **+78.87 / +94.14 pp** |
| **Overall KV Cache Hit Rate (`cached / input`)** | 82.95% | 92.91% | **92.05%** | **+9.10 pp** |
| **Non-First-Turn Prefix Breaks (`history_changed`)** | 33.3% (11/33, 6/6) | 0.0% (0/36) | **0.0% (0/29)** | **-100%** |
| **Total Input Tokens (sum / avg)** | 757,618 / 126,270 | 535,499 / 89,250 | **355,698 / 59,283** | **-53.1%** |
| **True Uncached Input (`input - cached`)** | 129,138 | 37,963 | **28,274** | **-78.1%** |
| **Total Output Tokens (sum / avg)** | 8,707 / 1,451 | 11,561 *(V1 regression)* | **8,279 / 1,380** | **-4.9%** *(-28.4% vs. V1)* |
| **Input / Output Token Ratio** | 87.0 : 1 | 46.3 : 1 | **43.0 : 1** | **-50.6%** |
| **Avg Model Turns / Tool Steps** | 6.50 / 8.33 | 7.00 / 8.50 | **5.83 / 7.17** | **-10.3% / -14.0%** |
| **Wall-Clock P50 / P95 / Avg (Server Model Avg)** | 12.3s / 18.4s / 13.8s (9.97s) | 9.3s / 21.3s / 14.25s (10.73s) | **9.3s / 15.2s / 10.72s (8.23s)** | P95 **-17.1%** *(-28.4% vs. V1)* |

### Stress Probes, Closing Discipline & Localization Signals

- **Isolated Stress Probe (3 tasks)**: Pass@1 **3/3**, Turn-1 KV hit **0.0% → 94.72%**, true uncached input **60,847 → 9,167 (-84.9%)**, wall-clock P50/P95 **12.3s/13.0s → 9.2s/11.1s**.
- **Closing False-Negative Stress Suite** (`closing-plan-and-lint`, `closing-missing-linter-plan`, backed by **116/116** harness unit tests): **100% Pass@1** (V1 4/4, V2 2/2), **0.0%** closing false negatives, verified missing-linter soft-pass (`COMPLETED` + sanitized `> [!NOTE]`), removed the `.pilot/settings.json` self-contradiction trap, and eliminated redundant post-green checks (**6/9 in V1 → 0/11 in V2**).
- **Pre-Flight & Inline Diagnostics**: `PreFlightLocator` completed in **0–7 ms** (avg **2.8 ms**) with **19/19 (100%)** read hit rate; `InlineCodeDiagnostics` recorded **0 errors / 0 timeouts** across 20 writes (`6–32 ms` on ordinary edits).

---

## 3. Wave 4 Visual QA & Frontend Design System Audit (Dec 8)

The Wave 4 design system overhaul was audited with [`pilot-web/frontend/scripts/visual-director-audit.mjs`](../pilot-web/frontend/scripts/visual-director-audit.mjs) across **36 scenarios** (34 Headless Chromium + 2 real Electron desktop across `1440×900`, `1024×768`, and `390×844` in both Light and Dark themes), advancing from Round 1 `REJECT` (`77d8f272`) to Round 2 **`VERDICT: APPROVE`** (`07368aaf`). See [WAVE4_VISUAL_QA_REPORT_2026-12-08.md](../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md).

| Quality Dimension | Round 1 (`77d8f272`) | Round 2 Final (`07368aaf`) |
| --- | ---: | ---: |
| **Overall Verdict & Visual Score** | REJECT (`8.0 / 10`) | **APPROVE (`9.3 / 10`, min `9.0`)** |
| **DOM Overlaps / WCAG 2.1 AA Contrast Failures** | `6` / `19` | **`0` / `0`** |
| **Document / Container Overflows / Console & Page Errors** | — | **`0` / `0` / `0` / `0`** |
| **60fps Streaming Stress (P50 / P95 / P99 / Max / >33.3ms)** | — | **`16.7 ms` / `16.7 ms` / `16.8 ms` / `16.8 ms` / `0`** |
| **Main CSS Gzip Bundle vs. Wave 3 (`51.72 kB`)** | — | **`46.72 kB` (-9.7%)**, `0.00 kB` vendor bloat |
| **Guardrail Unit Suites & Token Hygiene** | 11 open issues (2 P0, 5 P1, 4 P2) | **44/44 PASS**, **11/11 closed**, pure neutral dark (`\|B - R\| <= 4`), 0 `backdrop-filter: blur` |

---

## 4. Local Context Management, KV-Cache & Model Continuity Trials (Dec 12)

### A. DeepSeek KV-Cache Telemetry & Automatic Local Extractive Compaction

Recorded in [LOCAL_CONTEXT_2026-12-12.md](../evaluation/LOCAL_CONTEXT_2026-12-12.md) and [LOCAL_CONTEXT_TRIALS_2026-12-12.json](../evaluation/LOCAL_CONTEXT_TRIALS_2026-12-12.json) across `cc6113f6 → 7b5ab2df → eac417c7`:

- **Real Local `model.request` Telemetry (Dec 7–12, 22 sessions / 46 runs / 1,270 observed requests, 79.3M input tokens)**: Overall weighted KV cache hit rate reached **89.44%**. Append-only main turns (956 requests) averaged **98.06%** (464 requests hitting **99%**), whereas history-changed turns dropped to **37.64%** and separate-model compaction requests dropped to **3.81%**. This directly motivated **automatic local extractive compaction** for DeepSeek Flash/V4 (zero extra summary model call; manual toggle available for other models).
- **Read-Only 5-Turn `dsh` vs. Pilot (`long-chain` 16-module fixture, swapped order)**: Both achieved **10/10** exact JSON array match; merged KV hit was **Pilot 96.00% vs. `dsh` 95.24%** (Pilot used `-1,084` fewer uncached tokens and `+34,628` more total input—leading Turn 1 while `dsh` stayed tighter on follow-up first requests).
- **Unified-Runner Paired A/B (6 coding tasks × 2 swapped rounds = 12 runs/side, `deepseek-flash` high)**:
  - Within-budget full pass improved from **10/12 (A) → 11/12 (B)** (independent code tests **12/12** both sides, **0** false completions or timeouts).
  - Requests **140 → 133**, total input **1,756,840 → 1,532,398 (-12.8%)**, uncached input **107,176 → 92,526 (-13.7%**, with the long compaction task saving **13,560** uncached tokens = 93% of net savings), KV hit **93.90% → 93.96%**, tool errors **19 → 16**, wall time **235.7s → 242.2s (+2.8%)**.
- **Post-Merge Independent Retest (`7b5ab2df`, 6 tasks)**: **6/6 pass**, **93.57%** KV hit (66/66 observed), **0** false completions or retries.
- **Integrated Build Gate (`eac417c7`)**: Maven `verify` **3,665 passed / 17 skipped / 0 failed** (3,682 total), Web **917 unit tests + typecheck PASS**, Node standalone **343 passed / 1 skipped**, 7 generated schema/SDK artifacts in sync, 94-req / 81-tool continuity harness + 23-step Chromium browser audit PASS.

### B. Multi-Provider Protocol Continuity (`MODEL_ADAPTATION_2026-12-12.md`)

Running [`scripts/verify-model-continuity.mjs`](../scripts/verify-model-continuity.mjs) across **8 sessions / 94 model requests / 81 tool executions** (including a 52-step file run, server restart, stream disconnect, and 400/422 optional-field rejection recovery) against the unified 12-provider `ModelAdapter` (`ac73f246`):

- Missing required historical reasoning replay bugs: **58 → 0**
- Provider parameter mismatch errors: **73 → 0**
- `ModelAdapterTest` unit suite: **56/56 PASS**

---

## 5. Multi-SWE-bench-flash Comparative Baseline (Nov 27)

Pilot maintains its container-isolated **Multi-SWE-bench-flash** paired A/B evaluation as a reproducible historical comparative baseline ([Full Report](../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/REPORT.md), [per-task-matrix.json](../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/per-task-matrix.json)):

- **Dataset & Isolation**: Stratified 40-task subset of [ByteDance-Seed/Multi-SWE-bench-flash](https://huggingface.co/datasets/ByteDance-Seed/Multi-SWE-bench-flash) (**20 Java + 20 TypeScript** across 7 repositories: `jackson-databind`, `jackson-dataformat-xml`, `gson`, `jib`, `vuejs/core`, `darkreader`, `mui/material-ui`). **40/40 (100%)** passed 0-token golden-patch pre-verification ([meta](../evaluation/multi-swe-bench/datasets/flash-java-ts-40-verified.meta.json)). Every run used an ephemeral `mswebench/*` Docker container with patches/run scripts deleted and squashed Git history (**0/104** anti-cheat violations, **0** scorer anomalies).
- **Paired Interleaved A/B (`--interleave`, fixed `gpt-6.1-sol`)**: Comparing `v0-0caa2257` vs. `v1-9b862d35` task-by-task with a 30-minute cap and zero human intervention.

| Metric (40 Verified Tasks, Fixed `gpt-6.1-sol`) | `v0-0caa2257` (Before) | `v1-9b862d35` (After) | Change |
| --- | ---: | ---: | ---: |
| **Official `pass@1` (95% Wilson CI)** | **50.0%** (20/40, `[35.2%, 64.8%]`) | **60.0%** (24/40, `[44.6%, 73.7%]`) | **+10.0 pp** |
| **Strict `COMPLETED & Pass` (95% CI)** | **45.0%** (18/40, `[30.7%, 60.2%]`) | **57.5%** (23/40, `[42.2%, 71.5%]`) | **+12.5 pp** |
| — **Java Subset (20 tasks)** | 50.0% (10/20) | **75.0%** (15/20) | **+25.0 pp (5W / 0L)** |
| — **TypeScript Subset (20 tasks)** *(Official / Strict)* | 50.0% / 40.0% | 45.0% / 40.0% | -5.0 pp / 0.0 pp |
| **Avg Requests Before First Edit** | 9.87 | **5.85** | **-40.7%** |
| **Avg Model Requests / Task** | 29.0 | **23.1** | **-20.3%** |
| **Total Output Tokens** | 222,260 | **182,995** | **-17.7%** |
| **Prompt Cache Hit Rate** | 59.2% | **61.8%** | **+2.5 pp** |
| **Harness Edit-Loop / No-Patch Failures** | 2 / 1 | **0 / 0** | **Eliminated** |

- **Exact Two-Sided McNemar Test**: All 40 tasks Official 2×2 = `18 both / 2 v0-only / 6 v1-only / 14 neither` (`p = 0.289`); Strict 2×2 = `16 / 2 / 7 / 15` (`p = 0.180`). Java 20 tasks = `10 / 0 / 5 / 5` (**zero regressions**, `p = 0.0625`).
- **Repeat Consistency (`k=3`, 12 Stratified Tasks = 36 Runs, [ids](../evaluation/multi-swe-bench/datasets/flash-stability-12.ids.json))**: Official **`avg@3 = 55.6%`** (20/36), **`pass^3 = 50.0%`** (6/12), **`pass@3 = 58.3%`** (7/12). **11/12 (91.7%)** tasks produced identical outcomes across all 3 runs (**6/6 Java tasks had 0 variance**, `avg@3 = pass^3 = 66.7%`).
- **Deterministic Crash & SSE Recovery (0-Token)**: [`evaluation/harness/recovery-smoke.mjs`](../evaluation/harness/recovery-smoke.mjs) passed **8/8 assertions** ([recovery-smoke.json](../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/recovery-smoke.json)) — dual concurrent sessions survived hard process termination, durable tool results injected without replayed side effects, and SSE cursor replay showed zero gaps or duplicates.

---

## 6. Honest Boundaries & Resolved Follow-Ups

- **Model & Sample Boundaries**:
  - Multi-SWE-bench-flash (`n = 40`, `gpt-6.1-sol`) has full-set McNemar `p > 0.05`; results are reported with 95% Wilson CIs and `k=3` variance rather than claiming universal statistical significance.
  - Flash V0→V1→V2 (`--repeat 1`, `deepseek-flash`) is a fast architectural A/B below a `≥20 tasks × ≥3 repeats` statistical gate; `costUsd` was `null` (no static price table), and `RepoMap` (`code_symbol mode=map`) did not trigger on tiny 2–4 file fixtures (`0/11`).
  - Wave 4 Visual QA executed physical Chromium/Electron rendering on macOS arm64; Windows/Linux safe-area CSS (`data-desktop-chrome="win32"`) and script portability were statically verified, with physical Win/Linux pixel captures pending.
  - The 7 newly adapted Chat providers in `ModelAdapter` (Qwen, Kimi, OpenRouter, Groq, Mistral, MiniMax, xAI Grok) are verified via adapter/wire/loopback tests (`56/56`), not live commercial account billing runs.
- **Resolved Trace-Driven Follow-Ups (Dec 8–13)**:
  - Nov 27 post-edit lint & closing traps (global `eslint` vs. monorepo local `node_modules/.bin`, missing-linter false negatives, and redundant post-green checks) were addressed in the Dec 8–12 `LintGate` and verification updates (`de9eb2ff`, `cc30ba56`, `4c8c409c`, `271d8ea1`).
  - V2's two `create_file` overwrites on existing files were addressed on Dec 13 by adding dedicated `write_file` full-file rewrites (`399c47c4`) alongside unique `old_string` edits (`f8b4e370`).

---

## Related Documentation

- [Verification Approach](verification-approach.md) — Runtime-native verification architecture & host-side browser attribution
- [Reliability: Persistence, Restart & Soak](reliability.md) — 104-point reliability audit, `SIGKILL` tests, and soak metrics
- [Code Index Evaluation](index-evaluation.md) — `CodeIndex` / `CodeGraph`, `PreFlightLocator`, and LSP 3.17 measurements
- [Engineering Maturity & Improvement Status](improvement-status.md) — Consolidated Dec 2026 capability & verification ledger
