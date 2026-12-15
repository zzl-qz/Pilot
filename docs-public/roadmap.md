# Roadmap & Maturity Matrix

[English](roadmap.md) | [简体中文](zh-CN/roadmap.md)

> Last updated: 2026-12-15

This roadmap reflects Pilot's **actual December 2026 repository state**—distinguishing what is built and empirically verified today from what is intentionally deferred or still undergoing cross-platform physical validation.

---

## 1. Subsystem Maturity Matrix

| Subsystem | Status | Grounding & Known Boundaries |
| --- | --- | --- |
| **Core Agent Loop, KV-Cache & Compaction (`pilot-core`)** | **Mature** | Event-sourced loop, `PreFlightLocator` (`0–7 ms`, 19/19 hit), `InlineCodeDiagnostics` (`6–32 ms`), `write_file` + unique `old_string` edits, Flash V0→V2 **-51.8%** Turn-1 overhead / **94.14%** hot Turn-1 KV hit / **-78.1%** uncached input / **0%** prefix breaks, automatic local extractive compaction (**-13.7%** uncached input), plus Multi-SWE-bench baseline (**+10.0 pp** official `pass@1`). |
| **Multi-Provider `ModelAdapter` (12 Providers)** | **Mature (Wire-Verified)** | Unified adapter across OpenAI/Codex, Anthropic, Gemini, DeepSeek, Zhipu/Z.ai GLM (incl. Coding Plan) + Qwen, Kimi, OpenRouter, Groq, Mistral, MiniMax, xAI Grok; `ModelAdapterTest` **56/56**, continuity harness **58 → 0** missing reasoning & **73 → 0** param mismatches. *(7 newly adapted Chat providers verified via wire/loopback tests, not live commercial accounts.)* |
| **Runtime-Native Verification & Completion Bundles** | **Mature** | `ValidationLedger`, `WorkspaceFingerprint` `STALE` invalidation, host-side browser save attribution, multi-ecosystem scoped verification, missing-linter soft-pass (`0/11` redundant post-green loops), `pilot.policy.yaml`, JSON/Markdown Completion Bundles, and Task Capsule export/import API. *(Capsule import UI remains API-driven.)* |
| **Durability, Recovery & Backup/Restore** | **Mature** | SQLite WAL event store, SSE v3 (`protocol=3`, `event:heartbeat`) cursor replay, restart lease-race fix, process-level `SIGKILL` tests, 104-point reliability audit (`19` direct / `75` partial / `10` pending), 25 MiB log-writer fix (`>45.22s → 4.44s–5.65s`), soak harness (`29,481` req / `0` errors), verified backups, and offline `maintenance restore/rollback`. |
| **Permissions, MCP Trust & Plugin Contracts** | **Mature** | 4 permission modes (`AUTO` aligned with Full Access under non-bypassable `CommandRiskGuard` hard redlines), SHA-256 `configHash` + `toolHash` MCP pinning, 15 published capability contracts (`Contracts.java`), out-of-process stdio plugins (`ext.plugin_host@1`), Headless CLI (`exec / -p`), and ACP execution bridge. |
| **Skills, Rules & Slash Modes** | **Mature** | `AGENTS.md` + `@import` + subdirectory rules + `.pilot/rules`, **25 built-in skills**, external user compat discovery (`~/.agents`, `~/.agent`, `~/.claude`, `~/.cursor/skills`), 3-level progressive disclosure, composer chips, `/<name>` fallback. |
| **Browser Automation & Ego Lite Bridge** | **Active / Verified** | Isolated `browser_agent`, Playwright Chromium (3-anchor v2, ARIA sensitive masking, `storageState`, network mock, multi-tab popup reclaim), loopback CDP, Ego Lite (`EgoBrowserBackend`, `/ego-browser`, `releaseTurnControl()`), Take Control, handoff, `.replay.json` annotations, payment hard-blocks. |
| **OS Command Sandboxing** | **Platform-Scoped** | 3-tier `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS` across Global/Project/Session; macOS Seatbelt & Linux bubblewrap PTY device passthrough (covered by unit matrices & platform CI); Windows fail-closed restricted-token runner (`partial` enforcement, shared-cache SID `~37s → ~0.5s`, ACL repair/rollback). |
| **Web Workbench (Wave 4) & Electron Desktop** | **Active / Verified** | Wave 4 Visual QA **`APPROVE`** (36 scenarios, **0** overlaps, **0** contrast failures, 60fps `P99 16.8 ms`, CSS gzip **-9.7%**, score **9.3/10**); Generative UI HTML/SVG sandbox cards, inline Plan annotations, Antigravity/Codex sidebar states, composer chips, Doro executable task workbench, Electron 45 host + `jlink` bundler. *(Physical Win/Linux pixel checks & signed installers pending.)* |
| **Android Mobile Companion (`0.2.7-preview`)** | **Preview** | iroh 1.1.0 encrypted QUIC P2P/relay, idempotent receipts (`pilot/remote/2`), disconnect reconciliation, real-device cross-network testing completed. *(No background OS push, no iOS, 3-topology physical latency captures ongoing.)* |
| **Code Index & LSP 3.17 (`CodeIndex` / `LspPool`)** | **Active** | Warm lookups `36–55 µs` on 2,839 files (after `.pilot-eval`/`.pilot-maintenance` exclusion), Java/Python lexical precision fixes, LSP 3.17 Pull diagnostics & single `LspPool`. *(Identifier-level references; full-tree refresh hashing ~2.2s.)* |

---

## 2. December 2026 Completed Milestones (from Repository History)

- **Flash V0 → V1 → V2 Kernel, KV-Cache & Closing Discipline (`de9eb2ff`, `cc30ba56`, `4fd8c427`, `399c47c4`)**: `-51.8%` Turn-1 overhead, `0.0% → 94.14%` hot cross-session Turn-1 KV hits, `-78.1%` uncached input, `0%` prefix breaks, `0/11` redundant post-green checks, `write_file` + unique `old_string` fast edits, and `PreFlightLocator` + `InlineCodeDiagnostics`.
- **Wave 4 Design System, Generative UI & Workbench Polish (`07368aaf`, `02d851d2`, `8ef96803`, `e97f1e9c`, `ffb769dd`)**: Visual QA `APPROVE` (`9.3/10`, 0 overlaps/contrast failures, 60fps), Assistant Message Blocks v3 (`protocol=3`), Generative UI HTML/SVG sandbox cards (256 KB), inline Plan item-by-item annotations, custom wallpapers, Antigravity/Codex sidebar states, unified `SelectField`/`CopyButton`/loading buttons, composer skill/mode chips, and **Doro executable task workbench**.
- **12-Provider `ModelAdapter` & Local Extractive Compaction (`ac73f246`, `cc6113f6`, `eac417c7`)**: Added 7 adapted Chat providers + per-endpoint 400/422 optional-field rejection cache, fixed protocol replay (`58 → 0` missing reasoning, `73 → 0` param mismatches), shipped automatic local extractive compaction for DeepSeek Flash/V4, and verified full integrated build gate (**3,665** Maven + **917** Web + **343** Node tests).
- **Ego Lite Browser Integration & External Skill Discovery (`9ee25f20`, `b157b30e`, `bbdd7c39`, `7b6b7ab2`)**: `BrowserBackend.releaseTurnControl()`, `BrowserRuntime.forEgoSession()`, `EgoBrowserBackend` + `ego-bridge-template.mjs`, 25 built-in skills (incl. `ego-browser`), external user compat dirs (`~/.agents`, `~/.agent`, `~/.claude`, `~/.cursor/skills`), and `/<name>` fallback.
- **Headless CLI, ACP Bridge & Hardening (`e0a3c47a`, `17aef691`, `d4e844a2`, `c44bfc5a`, `c2a7ad44`)**: Headless `exec / -p` CLI, ACP execution bridge, macOS/Linux sandbox PTY passthrough, Shadow Git crash-safe snapshots, LSP 3.17 alignment, standard SSE `event:heartbeat`, 104-point reliability audit, and `scripts/dev-verify.mjs`.

---

## 3. Near-Term Engineering Priorities

Grounded in [benchmarks.md](benchmarks.md), [improvement-status.md](improvement-status.md), and the local workspace tracker `docs/DEVELOPMENT_PLAN.md` *(gitignored)*:

1. **Close Remaining Monorepo & Multi-Repeat Benchmark Coverage**: Building on Dec 8–12 `LintGate` and multi-ecosystem verification fixes (`de9eb2ff`, `cc30ba56`, `4c8c409c`, `271d8ea1`), expand automated regression coverage for custom TypeScript monorepo scripts and run multi-repeat (`≥3`) larger-N architectural benchmarks.
2. **Cross-Platform Physical Verification**: Execute physical Windows and Linux pixel checks for Wave 4 Visual QA, expand physical host logs via `node scripts/verify-desktop-host.mjs`, and publish standardized 3-topology physical mobile latency tables (`--measure`).
3. **UI Completeness for Task Capsules & Remaining Reliability Checkpoints**: Add first-class UI flows for Task Capsule import alongside existing export, and advance the remaining 10 pending direct-evidence items in the [104-point local reliability checklist](../evaluation/LOCAL_AGENT_CHECKLIST_2026-12-12.md).
4. **Large-Monorepo Indexing**: Evaluate on-disk persistent symbol indexing or an `mtime` fast path to bring incremental refreshes well under 1 second on very large repositories.

---

## 4. Intentionally Deferred (Not Current Scope)

- **Signed native installers, auto-update, and automatic app rollback** — deferred until formal distribution phase.
- **Worktree mid-merge crash-journal auto-rollback** — requires an explicit journal design before replacing the current safe manual-review boundary.
- **Multi-user accounts, RBAC, and hosted multi-tenant SaaS** — explicitly out of scope; see [Scope & Boundaries](scope.md).
- **Android background push & iOS app** — not scheduled in the current preview track.

---

## Related Documentation

- [Engineering Maturity & Improvement Status](improvement-status.md) — Detailed Dec 2026 test & build-gate evidence
- [Benchmarks & Verification](benchmarks.md) — Empirical Dec 2026 & Multi-SWE-bench reports
- [Scope & Boundaries](scope.md) — Intentional non-goals and trade-offs
- [CONTRIBUTING.md](../CONTRIBUTING.md) — How to propose changes and run verification gates
- `docs/DEVELOPMENT_PLAN.md` *(local checkout only, gitignored)* — Internal per-module issue and refinement tracker
