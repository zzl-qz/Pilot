# Verification Approach

[English](verification-approach.md) | [简体中文](zh-CN/verification-approach.md)

> Last updated: 2026-12-15

Many tools try to make AI completion claims checkable—external verification scripts (`donecheck`), CLI/editor hooks (`agent-done-or-not`), review plugins (`Crucible`), or prompt checklists. They share one structural pattern: **they wrap the agent from the outside** and inspect a single diff at a single point in time.

---

## 1. Why Pilot Builds Verification Into the Runtime

| Dimension | External Verification Wrappers | Pilot (Runtime-Native) |
| --- | --- | --- |
| **Evidence source** | User-wired external script run after the fact | Recorded natively alongside tool executions and command exit codes |
| **Coverage** | Usually a single code diff | Unified across code edits, office/report work products, browser observations, and command tasks |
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

## 3. Core Implementation Locations

| Capability | Source File |
| --- | --- |
| Evidence ledger (by session & candidate fingerprint) | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java) |
| Verdict evaluation (current workspace vs. latest evidence) | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java) |
| Tri-state verdicts, evidence & reason codes | [`ValidationSnapshot.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationSnapshot.java), [`ValidationEvidence.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationEvidence.java), [`ValidationReason.java`](../pilot-server/src/main/java/com/pilot/server/validation/ValidationReason.java) |
| Artifact fingerprinting | [`WorkspaceFingerprint.java`](../pilot-server/src/main/java/com/pilot/server/validation/WorkspaceFingerprint.java) |
| Work product verification binding | [`pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java`](../pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java) |
| Automatic revocation of human sign-off on stale edits | [`pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java`](../pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java) |

---

## 4. Boundaries

- This comparison is architectural, not a feature-count claim—lightweight external scripts can be simpler for single-tool CLI workflows.
- Pilot's ledger only covers files and commands observed through its runtime; out-of-band manual changes are never silently marked verified. See [Scope & Boundaries](scope.md).

---

## Related Documentation

- [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) — Exporting verifiable bundles and enforcing `pilot.policy.yaml`
- [Benchmarks & Verification](benchmarks.md) — Empirical Multi-SWE-bench evaluation of Pilot's verification harness
- [Reliability: Persistence, Restart & Soak](reliability.md) — Durability of tool ledgers across restarts
- [Scope & Boundaries](scope.md) — Explicit verification non-coverage
