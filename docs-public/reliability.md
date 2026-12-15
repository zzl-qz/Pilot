# Reliability: Persistence, Restart & Soak

[English](reliability.md) | [简体中文](zh-CN/reliability.md)

> Last updated: 2026-12-15

In large engineering repositories, the worst failure mode is not latency—it is corrupted state halfway through a run. This document records Pilot's automated durability evidence, crash-recovery boundaries, local soak testing harness, and redacted diagnostic export.

---

## 1. Automated Durability & Crash-Recovery Tests

| Test Suite | Coverage |
| --- | --- |
| `ServerDurabilitySoakTest` | Closes and reopens SQLite across 30 session-event rounds verifying contiguous sequence numbers, preserved state, and gap-free appends; 4 concurrent sessions maintain independent contiguous sequences; tool execution ledger reuses valid records across restarts and rejects reuse if files were modified. |
| `InterruptedRunRecoveryTest` | Transitions orphaned `RUNNING` and `WAITING_APPROVAL` sessions to `INTERRUPTED` on restart without silently resuming pending approvals or modifying terminal/empty sessions. |
| `TaskControlRecoveryTest` | Marks only orphaned `ACTIVE` task contracts as interrupted on restart while preserving `PAUSED`, `AWAITING_REVIEW`, `COMPLETED`, and `FAILED` states along with goals and acceptance criteria. |
| `RecoveryAndTimeTravelIntegrationTest` | End-to-end pre-write snapshots, checkpoint integrity checks, and rollback paths. |
| `SessionCoordinationServiceTest` | Concurrent workspace directory leases allow only one owner, detect parent/child path overlaps, and release cleanly on TTL expiration. |
| `SubagentRecoveryTest` | Finalizes orphaned `running` subagents to `stopped` / `INTERRUPTED` on restart without altering already-finished subagents. |
| `GitWorktreesRecoveryTest` | Cleans up stale worktree registrations whose directories vanished on disk without touching live worktrees. |
| `CommandTaskManagerHardKillTest` *(real process-level, `pilot-core`)* | Starts a background command in an isolated JVM and delivers `SIGKILL` to the owning process (bypassing graceful `close()`). On restart, orphaned `RUNNING` records become `INTERRUPTED`, the original PID is retained for manual inspection, the task is no longer counted as active for the directory, and neither recovery nor `stop` signals the stale PID (preventing PID-reuse hazards). Repeated restarts remain idempotent. |
| `GitWorktreesMergeCrashTest` *(real process-level, `pilot-server`)* | Delivers `SIGKILL` mid-way through a three-way worktree merge back into the primary workspace. Confirms the half-written state is never misreported as a completed handback, real `.git/index` stays clean, and server restart does not auto-replay or duplicate the partial merge. |

### Running the Suites

**macOS / Linux:**

```sh
./mvnw -o -pl pilot-server -am \
  -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,TaskControlRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**Windows (PowerShell):**

```powershell
.\mvnw.cmd -o -pl pilot-server -am `
  "-Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,TaskControlRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test
```

You can also run the repository-level reliability verifier via `node scripts/verify-reliability.mjs`.

---

## 2. Local Read-Only Soak Harness (`tools/soak-local.mjs`)

```sh
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
# Extended 8-hour soak:
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 28800 --concurrency 4
```

The soak harness exercises read-only endpoints (`health`, `sessions`, `projects`, `settings`) and reports total requests, error breakdown, and `p50` / `p95` / `p99` / `max` latencies.

**Recorded baseline (2026-12-13, 10s / 4 concurrency smoke)**:
- **29,481 requests**, **0 errors**
- Latency: **`p50 = 1 ms`**, **`p95 = 3 ms`**, **`p99 = 5 ms`**

---

## 3. Documented Crash Boundaries

All primary crash points are now covered by automated tests (including waiting-for-approval kills, running-subagent kills, stale worktree cleanup, tool-ledger restart reuse, command-owner `SIGKILL`, and mid-merge `SIGKILL`). Two intentional operational boundaries apply:

1. **Orphaned child processes after owner `SIGKILL`**: Pilot follows a strict **"never signal unowned PIDs"** policy because the OS may have recycled the PID after a crash. On restart, Pilot marks the task `INTERRUPTED` and retains the original PID so the user can inspect or terminate any surviving orphan process manually.
2. **Half-written worktree merge after `SIGKILL`**: Pilot follows a **"no silent auto-rollback"** policy if a host crashes mid-merge. Partial files remain visible in the workspace without contaminating `.git/index`, and restart never silently retries or duplicates the merge—the user reviews and resolves the working tree explicitly. Tightening this into one-click crash-journal rollback is tracked as a future design decision rather than guessed at silently.

---

## 4. Redacted Diagnostic Export & Live Environment View

Open **Settings → Diagnostics → Export Diagnostics** (or call `GET /api/diagnostics/export?sessionId=...`) to generate a redacted JSON bundle (`sanitized=true`) containing:

- `environment`: Runtime mode (`classes` vs. `jar`), `dataDir`, `tempDir`, active sandbox mode, availability, enforcement strength (`full` / `partial`), and platform summary.
- The most recent 200 session events, recent failed model requests (status code, retry count, latency), and the startup recovery report.

**Recorded export snapshot (2026-12-13, ephemeral Windows test instance)**:

```text
runtime=classes
dataDir=E:\PilotData\data-diag-test
tempDir=E:\PilotData\data-diag-test\tmp
sandbox mode=WORKSPACE_WRITE available=true enforcement=partial
sanitized=true
```

Every text field passes through `SecretScrubber` before assembly and the entire JSON bundle undergoes a final recursive redaction pass—API keys, cookies, bearer tokens, and passwords are never included. **Settings → Diagnostics** displays the same live runtime environment directly in the UI without requiring an export first.

---

## Related Documentation

- [Benchmarks & Verification](benchmarks.md#4-deterministic-crash--sse-recovery-verification-0-token) — 0-token `SIGKILL` + SSE cursor recovery verification (`8/8` assertions)
- [Engineering Maturity & Improvement Status](improvement-status.md) — Complete hardening test matrix
- [Deployment & Operations](deployment-and-operations.md#6-backup-offline-restore--rollback) — Verified backups and offline `maintenance restore` / `rollback`
- [Windows Command Sandbox](windows-sandbox.md) — Fail-closed Windows sandbox behavior and ACL recovery
