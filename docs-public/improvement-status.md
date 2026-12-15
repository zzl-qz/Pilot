# Engineering Maturity & Improvement Status

[English](improvement-status.md) | [简体中文](zh-CN/improvement-status.md)

> Last updated: 2026-12-15

This status log tracks Pilot's core hardening track—**Command Sandbox Modes → Durability & Crash Recovery → Subagent Bounds → Code Index Scale → Diagnostics & Extensibility**—pairing each completed capability with its concrete automated test or empirical evidence.

---

## 1. Completed & Verified Capabilities

| Capability | Current Status | Verification Evidence |
| --- | --- | --- |
| **3-Tier Sandbox Modes** | `READ_ONLY`, `WORKSPACE_WRITE`, and `FULL_ACCESS` across Global → Project → Session precedence (`SESSION > PROJECT > GLOBAL`). | `OsSandboxTest`, `PermissionSettingsTest`, `EffectivePermissionResolverTest`, `ProjectControllerTest`, `SessionApiTest`, `RunCommandToolTest` (end-to-end tool execution) |
| **Fail-Closed Sandbox & Honest Reporting** | Missing runner or ACL authorization failure blocks command execution (exit `127`); `/api/health` and tool results report `partial` honestly on Windows. | `OsSandboxTest`, `DiagnosticsExportControllerTest` |
| **Windows Sandbox Performance** | Fixed shared-cache SID avoids rewriting `.m2`/cache ACLs per workspace; repeat tool runs dropped from **~37s → ~0.5s**. | Measured baseline & [Windows Command Sandbox](windows-sandbox.md) |
| **Absolute `--workdir` Preservation** | Windows runner supports `--workdir`, ensuring linked extra workspace roots are not overwritten by the primary root. | `RunCommandToolTest.runsInExtraRootWhenWorkdirIsAbsolute` |
| **Persistence & Restart Continuity** | Gap-free monotonic event sequences across restarts, concurrent-session isolation, and fingerprint-checked tool-ledger reuse. | `ServerDurabilitySoakTest` |
| **Interrupted State Recovery** | Clean recovery across active runs, task contracts, subagents, pending approvals, and vanished Git worktrees. | `InterruptedRunRecoveryTest`, `TaskControlRecoveryTest`, `SubagentRecoveryTest`, `GitWorktreesRecoveryTest` |
| **Process Cleanup & Hard-Kill Safety** | Timeout, manual stop, manager shutdown, real process-level `SIGKILL` command-owner & mid-merge tests without signaling stale PIDs. | `CommandTaskManagerTest`, `CommandTaskManagerHardKillTest`, `GitWorktreesMergeCrashTest`, `RuntimeChaosStressTest` |
| **Subagent Safety Caps** | Hard runtime ceilings: max depth **3**, max steps **18**, max spawns per run **6**, max concurrent subagents **4**. | Core runtime constants & `SubagentDualModeAndDepthTest` |
| **Workspace Code Index** | Synthetic 300-file scale suite + real-repo 2,839-file baseline after excluding `.pilot-eval` and `.pilot-maintenance`. | `CodeIndexScaleTest`, `CodeIndexAndGraphTest`, [Code Index Evaluation](index-evaluation.md) |
| **Live Diagnostics & Redacted Export** | Both **Settings → Diagnostics** and `GET /api/diagnostics/export` report runtime mode, `dataDir`, `tempDir`, sandbox mode, and enforcement level with recursive `SecretScrubber` redaction. | `DiagnosticsExportControllerTest` |
| **Ego Lite & External Skill Discovery** | Built-in `ego-browser` skill + per-turn `/ego-browser` routing (`releaseTurnControl()`), 25 built-in skills, `~/.agents|~/.agent|~/.claude|~/.cursor/skills` discovery, and `/<name>` fallback. | `EgoBrowserBackendTest`, `BrowserModeTest`, `SkillCatalogTest`, `SkillServiceTest`, `pilot-web` unit suites |

---

## 2. Intentionally Deferred Items

- **Expanded OS-wide JVM kill matrix**: Real process-level `SIGKILL` coverage is already in place for command owners (`CommandTaskManagerHardKillTest`) and worktree merges (`GitWorktreesMergeCrashTest`), alongside metadata recovery in `CommandTaskManagerTest`. Additional synthetic kill permutations have diminishing returns until crash-journal rollback is designed.
- **Native signed installers, auto-update & automatic rollback**: Deferred to the formal product distribution stage (self-contained `jlink` desktop archives already exist via `scripts/package-desktop-release.mjs`).
- **Persistent on-disk symbol index / `mtime` fast path**: Re-indexing 2,839 files currently takes ~2.2s, which is acceptable for medium-to-large repositories; persistent indexing is deferred until monorepo demand requires it.
- **Physical multi-OS sandbox runs on every host**: Unit argument-generation matrices cover macOS Seatbelt and Linux bubblewrap; physical macOS/Linux verification is executed per platform CI and host runners rather than inferred from a single OS.

---

## 3. Reproducing Verification Locally

**macOS / Linux:**

```sh
./mvnw -o -pl pilot-core -am -Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

./mvnw -o -pl pilot-server -am \
  -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

**Windows (PowerShell):**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

.\mvnw.cmd -o -pl pilot-server -am `
  "-Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

For a unified cross-module verification run, use `node scripts/dev-verify.mjs --quick` (or `--all`).

---

## Related Documentation

- [Roadmap & Maturity Matrix](roadmap.md) — Subsystem maturity table and upcoming milestones
- [Reliability: Persistence, Restart & Soak](reliability.md) — Detailed durability test coverage and crash boundaries
- [Windows Command Sandbox](windows-sandbox.md) — Windows restricted-token sandbox design & ACL repair
- [Code Index Evaluation](index-evaluation.md) — Symbol indexing scale and query latency measurements
