# Verification Approach

[English](verification-approach.md) | [简体中文](zh-CN/verification-approach.md)

> Last updated: 2026-12-15

Many tools try to make AI completion claims checkable—external verification scripts (`donecheck`), CLI/editor hooks (`agent-done-or-not`), review plugins (`Crucible`), or prompt checklists. They share one structural pattern: **they wrap the agent from the outside** and inspect a single diff at a single point in time.

---

## 1. Why Pilot Builds Verification Into the Runtime

| Dimension | External Verification Wrappers | Pilot (Runtime-Native) |
| --- | --- | --- |
| **Evidence source** | User-wired external script run after the fact | Recorded natively alongside tool executions, command exit codes, and host-side browser observations |
| **Coverage** | Usually a single code diff | Unified across code edits, office/report work products, browser observations, and multi-ecosystem command checks |
| **Artifact binding** | Tied to a commit or one-off check invocation | Bound to workspace/file content fingerprints (`WorkspaceFingerprint`); any subsequent edit automatically marks prior evidence `STALE` (`ValidationReason.STALE_CANDIDATE`) |
| **Cross-surface consistency** | Tied to one terminal or editor | Web, Electron Desktop, and Android Mobile read the exact same `ValidationLedger` and 8-character fingerprint prefix |
| **Staleness** | Rarely modeled as a first-class state | First-class status distinct from `UNVERIFIED` (never checked) and `FAILED` |

**In one sentence**: external wrappers answer *"was there ever evidence?"*; Pilot also answers ***"is that evidence still valid right now?"***

---

## 2. Tri-State Verdict Lifecycle

```mermaid
stateDiagram-v2
    [*] --> UNVERIFIED
    UNVERIFIED --> VERIFIED : "Required checks pass (exit 0) for current WorkspaceFingerprint"
    VERIFIED --> STALE : "Any tracked file modified (ValidationReason.STALE_CANDIDATE)"
    STALE --> VERIFIED : "Fresh verification passes on updated fingerprint"
    UNVERIFIED --> FAILED : "Policy check or verification command fails"
    FAILED --> VERIFIED : "Fix applied & fresh verification passes"
```

---

## 3. December 2026 Verification Discipline Upgrades

Based on trace audits and the December 2026 evaluation runs ([V2 Final Report](../evaluation/V2_FINAL_FLASH_2026-12-08.md), [Local Agent Quality](../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md)), Pilot hardened four verification invariants:

1. **Host-Side Browser Save Attribution**: Clicking a button is no longer equated with a saved state. `browser_agent` records host-side observations that verify the action, active tab, required confirmation text, and source revision—catching HTTP 500 save failures and retry regressions accurately instead of trusting agent prose.
2. **Multi-Ecosystem Scoped Verification & Stale-Report Isolation**: Project test detection covers Node/TypeScript, Java (Maven/Gradle), Go, Python, and Rust toolchains with dynamic timeout scaling for multi-module builds (`c92a5cb4`). Non-Maven commands in mixed repositories are isolated from reading stale Surefire XML reports (`3b896145`), and skipped/enumerated test runs are strictly separated from real passing executions.
3. **Missing-Linter Soft-Pass & Zero Redundant Post-Green Loops**: When an optional project linter is absent in the host environment, `LintGate` emits a sanitized `> [!NOTE]` and allows a verified `COMPLETED` verdict instead of looping into a false negative. Across the Dec 8 closing stress suite, redundant post-green checks dropped from **6/9 (V1) → 0/11 (V2)** with **0.0%** closing false negatives.
4. **Immediate Post-Edit Inline Diagnostics**: `InlineCodeDiagnostics` runs lightweight checks (`6–32 ms` on ordinary edits) right after `edit_file` / `write_file` mutations so syntax or import breaks surface before the final completion gate.

The default coding run no longer executes a hidden project test suite behind the model. The model chooses and runs checks through ordinary visible tools, and the runtime binds their real results to the workspace fingerprint in the evidence ledger. Completion stays with the model, as in DSH; a pre-existing or unrelated build failure is reported as evidence instead of silently turning the task into `VERIFICATION_FAILED`.

---

## 4. Core Implementation Locations

| Capability | Source File |
| --- | --- |
| Evidence ledger (by session & candidate fingerprint) | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java) |
| Verdict evaluation (current workspace vs. latest evidence) | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java) |
| Tri-state verdicts, evidence & reason codes | [`ValidationSnapshot.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationSnapshot.java), [`ValidationEvidence.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationEvidence.java), [`ValidationReason.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationReason.java) |
| Artifact fingerprinting | [`WorkspaceFingerprint.java`](../pilot-server/src/main/java/com/pilot/server/validation/WorkspaceFingerprint.java) |
| Work product verification binding | [`pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java`](../pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java) |
| Automatic revocation of human sign-off on stale edits | [`pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java`](../pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java) |

---

## 5. Boundaries

- This comparison is architectural, not a feature-count claim—lightweight external scripts can be simpler for single-tool CLI workflows.
- Pilot's ledger only covers files, commands, and browser runs observed through its runtime; out-of-band manual changes are never silently marked verified. See [Scope & Boundaries](scope.md).

---

## Related Documentation

- [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) — Exporting verifiable bundles and enforcing `pilot.policy.yaml`
- [Benchmarks & Verification](benchmarks.md) — Empirical Dec 2026 & Multi-SWE-bench evaluation of Pilot's verification harness
- [Reliability: Persistence, Restart & Soak](reliability.md) — Durability of tool ledgers across restarts
- [Scope & Boundaries](scope.md) — Explicit verification non-coverage
