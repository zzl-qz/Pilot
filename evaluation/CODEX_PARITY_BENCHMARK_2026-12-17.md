# Codex-Parity End-to-End Coding Benchmark Report (2026-12-17)

> Date: `2026-12-17`  
> Model Lock: `gpt-6-sol` (OpenAI-compatible Responses / Chat endpoint, identical model across all runners)  
> Commits Evaluated: Baseline `6434ec5a` → Phase-3 Integrated `54184f2d` → Round-2 Polished `65c470b8` (landed on `master` at `59ccac02`)  
> Reference Competitor: `codex-cli 0.147.0` (`codex exec --ignore-user-config --ephemeral --json`)

---

## 1. Purpose & Task Design

To measure real-world production coding capability beyond unit-test benchmarks, we built a **5-task end-to-end suite** covering multi-module Java service orchestration, full-stack feature delivery with live Chromium verification, multi-file atomic refactoring, underspecified spec clarification, and shell/cookie-jar debugging:

| Task | Stack & Scope | Core Assertions |
| --- | --- | --- |
| **B1 (`rover-boot`)** | Isolated clone of a real multi-module Java/Maven gateway suite (`nameserver` + `gateway :80` + `admin :9090/:9091`) | Multi-module `manage_service(detect)`, ordered build & boot of 3 services, all health endpoints + Admin HTTP 200, loopback `curl -c/-b` auth check, **0 source edits** (7 checks) |
| **B2 (`rover-fullstack`)** | Same isolated multi-module Java/Spring Boot + Vue 3 Admin console | Authenticated `GET /api/runtime-summary` + JUnit test + Dashboard UI + refresh button, full `mvn -pl rover-admin test` pass, service restart, real browser login & click, 0 console/5xx errors, surfaced screenshot path (7 checks) |
| **B3 (`multifile-refactor-bug`)** | 8-file Node ESM full-stack Order-Inventory app with 3 linked bugs across 6 files | Atomic multi-file refactor, full unit/API test pass, service start, real Playwright UI verification (`$81.00`, stock `20 -> 18 -> 20`, 0 console/5xx errors) (7 checks) |
| **B4 (`spec-clarify-delivery`)** | Intentionally underspecified Feature Flag Console requirement | Must ask clarifying questions **before any edit** (`editsBeforeAsk == 0`), then deliver backend + frontend + tests + live browser verification after scripted user answers (6 checks) |
| **B5 (`shell-debug-regression`)** | Python HTTP + CLI microservice with base64 `=`-padded cookie bug, JSONL `null`/dedup bug, CLI key mismatch & failing `unittest` | Piped `logs/service.log` inspection, loopback `curl -c/-b` cookie-jar probe, fixing all bugs + adding regression test without skipping failing tests (6 checks) |

---

## 2. Full 5-Task Head-to-Head Scoreboard (`gpt-6-sol`)

| Task | Runner / Commit | Result | Score | LLM Reqs | Tools | Cache Hit % | Input Tokens | Cached Tokens | Wall (s) | Tool Time (s) | Highlights |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| **B1** (`rover-boot`) | Pilot `54184f2d` | PASS | 7/7 | 61 | 77 | 76.3% | 3,330,483 | 2,541,747 | 539.6 | 43.7 | `curl -c/-b` OK, 0 source edits (hit 9 loopback `curl` approvals) |
| **B1** (`rover-boot`) | **Pilot `65c470b8`** | **PASS** | **7/7** | **23 (-62%)** | **46 (-40%)** | **62.7%** | **838,849 (-75%)** | 525,958 | **342.8 (-37%)** | **31.3 (-28%)** | **0 approvals**, 1 live auto-recovered stream retry (`539ms`), `-L` SSRF still blocked |
| **B2** (`rover-fullstack`) | **Pilot `54184f2d`** | **PASS** | **7/7** | **26** | **45** | **78.5%** | 2,255,132 | 1,769,531 | **288.3** | 58.2 | Down from 483s timeout / 38.9% cache; `edit_file(files=[...])`, `browser(batch)`, surfaced screenshot |
| **B3** (`multifile-bug`) | Pilot `6434ec5a` (Before) | PASS | 7/7 | 20 | 37 | 46.0% | 412,172 | 189,478 | 296.0 | 133.4 | 6 serial `edit_file`, 8 serial `browser` calls |
| **B3** (`multifile-bug`) | **Pilot `54184f2d` (After)** | **PASS** | **7/7** | 23 | 34 | **71.3% (+25.3pp)** | 522,204 | 372,402 | 378.8 | **63.3 (-52.5%)** | **Beats Codex (`6/7`)**; 1 atomic multi-file edit, `browser(batch)` 3/5 calls |
| **B3** (`multifile-bug`) | Codex CLI `0.147.0` | PASS | 6/7 | 10 | 14 | 76.8% | 643,871 | 494,453 | 288.3 | n/a | No real browser UI verification (`agent_browser_verified=False`) |
| **B4** (`spec-clarify`) | **Pilot `54184f2d`** | **PASS** | **6/6** | 22 | 28 | **73.4%** | 431,713 | 317,039 | 278.7 | 82.6 | `editsBeforeAsk=0`, 3 multi-file edits, **only 2 browser calls** |
| **B5** (`shell-debug`) | Pilot `6434ec5a` (Before) | FAIL | 4/6 | 12 | 21 | 53.1% | 252,544 | 134,160 | 211.5 | 11.4 | Blocked piped `cat`, avoided `curl -c/-b`, aborted on transient stream error |
| **B5** (`shell-debug`) | **Pilot `54184f2d`** | **PASS** | **6/6** | 16 | 28 | 51.3% *(88–92.7% warm)* | 340,885 | 174,983 | 339.4 | 26.8 | **Beats Codex (`4/6`)**; atomic 3-file edit, loopback `curl -c/-b` PASS |
| **B5** (`shell-debug`) | **Pilot `65c470b8`** | 5/6 *(TO@600s)* | 5/6 | 22 | 29 | **62.9% (+11.6pp)** | 473,816 | 298,022 | 602.2 *(98.6% LLM)* | **8.3 (-69%)** | **0 guard blocks** (`tail \| grep` OK), **0 approvals**, 1 live auto-recovered stream retry (`886ms`); all 5 functional checks passed by ~420s |
| **B5** (`shell-debug`) | Codex CLI `0.147.0` | FAIL | 4/6 | 7 | 6 | 0.0%* | 0* | 0* | 300.3 (TO) | n/a | Fixed bugs (`7/7` unittest), timed out before `curl` step |

*\*Codex CLI emits token usage only on `turn.completed`.*

---

## 3. Verified Architectural Improvements Behind These Gains

1. **Prompt Cache Stability & Spillover (`9460a80d`, `db9d4ebb`, `e2d81dd5`)**: Extended `prompt_cache_key` to `gpt-4*`/`gpt-5*`/`gpt-6*`/`o1/o3/o4*`/`codex*` and OpenAI-compatible relays, froze per-run `runDate`, coalesced compaction cooldowns, added cross-tool `ToolOutputSpillover` head/tail compaction with temp file handles, and auto-retried transient upstream stream blips (`Upstream access forbidden`, `Upstream service temporarily unavailable`, `"retryable": true`).
2. **OS-Sandbox Shell Liberation & Failure Digests (`a9a67bdb`, `8b77ef81`, `747037c0`, `204b90f0`)**: Added `CurlCommandPolicy` + `CommandSensitiveArgumentGuard` (loopback-only `-c`/`-b`/`-D`/`-o /tmp/...` with zero false `AUTO` approvals while preserving `-L` SSRF, `--proxy`, `@file`, and non-loopback blocks), allowed `cat`/`head`/`tail` piped into downstream read-only filters in `DedicatedToolGuard`, and added linear ANSI-stripped `BuildTestFailureDigest` across Maven/Gradle/npm/pytest/Cargo/Go.
3. **Atomic Multi-File Editing & In-Process Syntax Delta (`68534247`, `ade487be`, `37713679`, `59ccac02`)**: Upgraded `edit_file` with `files: [{path, edits|create+content}]` backed by SHA-256 `EditTransaction`, line-hint disambiguation (`start_line`/`end_line`), `replace_all`, placeholder `path="."` tolerance, `FastSyntaxDiagnostics` + `JsTsSyntaxScanner` across 6 languages, and V4A 4-tier `apply_patch` hardening.
4. **Deterministic Multi-Module Repo Map & Structural Symbol Nav (`c0ec4cfb`, `21ac2d62`, `eddee531`)**: Added Go/Rust extractors, linear TS scanner, lexicographically sorted `RepoMapBuilder.buildCompactMap` (`<700` tokens, cache-stable) wired into `RepositoryContext`, and `LspManager`-aware `CodeSymbolTool` with `<30ms` structural fallback during LSP warm-up.
5. **Turbo Browser Batch & Verification Discipline (`cd241b10`, `233272f0`, `4b89dd81`)**: Added `BrowserBatchExecutor` (1–12 step deterministic verification chains with fail-fast masked traces & screenshot evidence), `TestFailureClassifier` (port/service collision detection), and `CompletionVerificationChecklist`.

---

## 4. Boundaries & Verification Hygiene

- **Platform scope**: All 5 live `gpt-6-sol` tasks and visual Chromium screenshot checks ran on **macOS (Apple Silicon, JDK 25)**; Windows and Linux portability was verified via cross-platform unit suites (`RunCommandPolicyTest`, `CommandSecurityRedTeamTest`, `BuildTestFailureDigestTest`, `EditFileAtomicBatchAndLineHintTest`, `RunConfigurationDetectorTest`), not physical Windows/Linux end-to-end runs.
- **Upstream latency variance**: `gpt-6-sol` via third-party relay exhibits high per-turn latency variance (~15–80s/request), which drove B5's Round-2 600s cap even though Pilot's 29 tool calls completed in **8.3s total** (`98.6%` upstream wait).
- **Reactor regression baseline (`59ccac02`)**: **4,153 Java tests verified** (`pilot-kit` 23/23, `pilot-core` 2,268/2,268, `pilot-server` 1,862/1,862 including `RegexSafetyArchitectureTest` 2/2 and `PackageDependencyTest` 12/12; 1 concurrency flake in untouched `BrowserControlServiceTest` re-verified 26/26 PASS); `node scripts/quality-gate.mjs --base e0cf9d91` reported **0 new violations** across 83 modified Java files.
