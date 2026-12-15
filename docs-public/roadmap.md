# Roadmap & Maturity Matrix

[English](roadmap.md) | [简体中文](zh-CN/roadmap.md)

> Last updated: 2026-12-15

This roadmap reflects Pilot's **actual repository state**—distinguishing what is built and verified today from what is intentionally deferred or still undergoing cross-platform physical validation.

---

## 1. Subsystem Maturity Matrix

| Subsystem | Status | Grounding & Known Boundaries |
| --- | --- | --- |
| **Core Agent Loop & Prompt Cache Discipline (`pilot-core`)** | **Mature** | Event-sourced loop, pre-flight localization, 4-tier hysteresis `ContextBudget`, two-stage compaction, OpenAI Chat/Responses & Anthropic SSE streaming, Multi-SWE-bench A/B verified (`+10.0 pp` official `pass@1`, `-40.7%` requests before first edit). |
| **Runtime-Native Verification & Completion Bundles** | **Mature** | `ValidationLedger`, `WorkspaceFingerprint` `STALE` invalidation, `pilot.policy.yaml`, JSON/Markdown Completion Bundles, and Task Capsule export/import API. *(Capsule import UI remains API-driven.)* |
| **Durability, Recovery & Backup/Restore** | **Mature** | SQLite WAL event store, SSE cursor replay, crash recovery tests (incl. process-level `SIGKILL` tests), read-only soak harness (`29,481` req / `0` errors), verified backups, and offline `maintenance restore/rollback`. |
| **Permissions, MCP Trust & Plugin Contracts** | **Mature** | 4 permission modes, `CommandRiskGuard`, SHA-256 `configHash` + `toolHash` MCP pinning, 15 published capability contracts (`Contracts.java`), and out-of-process stdio plugins (`ext.plugin_host@1`). |
| **Skills, Rules & Slash Modes** | **Mature** | `AGENTS.md` + `@import` + `.pilot/rules`, 25 built-in skills, external user compat discovery (`~/.agents`, `~/.agent`, `~/.claude`, `~/.cursor`), 3-level progressive disclosure, composer chips, `/<name>` fallback. |
| **Browser Automation & Ego Lite Bridge** | **Active / Verified** | Isolated `browser_agent`, Playwright Chromium, loopback CDP, Ego Lite (`EgoBrowserBackend`, `/ego-browser`, `releaseTurnControl()`), Take Control, handoff, `.replay.json` annotations, payment hard-blocks. |
| **OS Command Sandboxing** | **Platform-Scoped** | 3-tier `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS` modes across Global/Project/Session. Windows restricted-token runner is fail-closed (`partial` enforcement) with ACL repair/rollback; macOS Seatbelt & Linux bubblewrap covered by unit matrices and platform CI. |
| **Web Workbench & Electron Desktop** | **Active / Verified** | React 19 + TypeScript 6 modularized workbench, CodeMirror 6, universal preview, sidebar status UI, Electron 45 host with `workbench-security.mjs` and `jlink` release bundler. *(Signed native installers & auto-update deferred.)* |
| **Android Mobile Companion (`0.2.7-preview`)** | **Preview** | iroh 1.1.0 encrypted QUIC P2P/relay, idempotent receipts (`pilot/remote/2`), disconnect reconciliation, real-device cross-network testing completed. *(No background OS push, no iOS, broader OEM/3-topology latency captures ongoing.)* |
| **Code Index (`CodeIndex` / `CodeGraph`)** | **Active** | Fast warm lookups (`36–55 µs` on 2,839 files) after excluding `.pilot-eval`/`.pilot-maintenance`. *(Identifier-level references; full-tree refresh hashing ~2.2s.)* |

---

## 2. Recently Completed Milestones (from Repository History)

- **Ego Lite Browser Integration & Skill Routing**: `BrowserBackend.releaseTurnControl()`, `BrowserRuntime.forEgoSession()`, `EgoBrowserBackend` + `ego-bridge-template.mjs`, built-in `ego-browser` skill, and per-turn `/ego-browser` routing forcing `act` mode.
- **External Skill Compatibility & Composer Ergonomics**: Automatic discovery of `~/.agents/skills`, `~/.agent/skills`, `~/.claude/skills`, and `~/.cursor/skills`, `/<name>` fallback for skills without explicit `command`, composer skill/mode chips, and streamlined sidebar session status indicators.
- **Three-Tier Fail-Closed Command Sandbox & Diagnostics**: Global/Project/Session sandbox modes (`READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS`), Windows ACL repair/rollback script, shared cache SID speedup (`~37s → ~0.5s`), and live Diagnostics environment + redacted bundle export.
- **Hard-Kill Crash Proofs & Codebase Modularization**: Real process-level `SIGKILL` tests (`CommandTaskManagerHardKillTest`, `GitWorktreesMergeCrashTest`), modularized frontend `store/` / `api/` / CSS, unified `scripts/dev-verify.mjs`, and OpenAPI/Event schema + TS/Python SDK generation (`scripts/gen-schema.mjs`).
- **Harness Discipline (`openspec/changes/`)**: Completed change tracks including `align-mature-agent-loop`, `evidence-guided-investigation`, `optimize-prompt-cache-stability`, `tighten-harness-discipline`, `harden-agent-and-export-session`, `reduce-agent-friction`, and `production-ui-polish`.

---

## 3. Near-Term Engineering Priorities

Grounded in [benchmarks.md](benchmarks.md), [improvement-status.md](improvement-status.md), and the local workspace tracker `docs/DEVELOPMENT_PLAN.md` *(gitignored)*:

1. **TypeScript & Monorepo Verification Polish**: Address trace-audited gaps from Multi-SWE-bench (recognizing custom Mocha/monorepo test invocations in `CompletionGate` and preferring local `node_modules/.bin` / `pnpm exec` over global `eslint` in post-edit lint).
2. **Cross-Platform Physical Verification**: Expand physical-machine verification logs across Windows, Linux desktop, and macOS hosts (`node scripts/verify-desktop-host.mjs`) plus full 3-topology physical mobile latency tables (`--measure`).
3. **UI Completeness for Handoff & Operations**: Add first-class UI flows for Task Capsule import alongside existing export, and continue converging remaining module checklists tracked in `docs/plans/`.
4. **Large-Monorepo Indexing**: Evaluate on-disk persistent symbol indexing or an `mtime` fast path to bring incremental refreshes well under 1 second on very large repositories.

---

## 4. Intentionally Deferred (Not Current Scope)

- **Signed native installers, auto-update, and automatic app rollback** — deferred until formal distribution phase.
- **Worktree mid-merge crash-journal auto-rollback** — requires an explicit journal design before replacing the current safe manual-review boundary.
- **Multi-user accounts, RBAC, and hosted multi-tenant SaaS** — explicitly out of scope; see [Scope & Boundaries](scope.md).
- **Android background push & iOS app** — not scheduled in the current preview track.

---

## Related Documentation

- [Engineering Maturity & Improvement Status](improvement-status.md) — Detailed test evidence for recently completed hardening
- [Benchmarks & Verification](benchmarks.md) — Empirical Multi-SWE-bench results and trace-driven follow-ups
- [Scope & Boundaries](scope.md) — Intentional non-goals and trade-offs
- [CONTRIBUTING.md](../CONTRIBUTING.md) — How to propose changes and run verification gates
- `docs/DEVELOPMENT_PLAN.md` *(local checkout only, gitignored)* — Internal per-module issue and refinement tracker
