# Completion Bundles, Policy-as-Code & Task Capsules

[English](completion-capsule.md) | [简体中文](zh-CN/completion-capsule.md)

> Last updated: 2026-12-15

These three runtime primitives turn "the agent says it's done" into an auditable, portable deliverable—leaving verifiable evidence outside the model's prose.

---

## 1. Completion Bundles

Export verifiable completion artifacts for any session:

- `GET /api/sessions/{id}/completion` — Machine-readable JSON bundle.
- `GET /api/sessions/{id}/completion/markdown` — Paste-ready Markdown summary for PRs or tickets (also one-click copyable via `CopyButton` in the workbench inspector).
- `POST /api/sessions/{id}/completion/verify` — Re-checks whether existing evidence still matches current workspace file fingerprints without silently re-running shell commands.

A Completion Bundle records:
- Original goal, constraints, acceptance criteria, plan completion count (e.g., `4/4`), and mid-run corrections.
- Verification verdict (`VERIFIED` / `STALE` / `UNVERIFIED`) with machine-readable reason codes.
- Evidence entries: artifact fingerprints, touched files, commands, exit codes, environment fingerprint, and run ID.
- Host-side browser evidence (`browserEvidence`): verified visited origins, action + active tab + required text + source revision attribution (separating click completion from HTTP 500 save failures), screenshot/replay paths, downloads, blocked actions, and errors.
- Changed files and per-file diffs (when snapshots exist), required vs. missing policy checks, missing-linter soft-pass `> [!NOTE]` advisories when applicable, and next-step guidance.

**Critical invariant**: Modifying any tracked file immediately transitions prior evidence to **`STALE`** rather than reusing outdated sign-offs.

**macOS / Linux:**

```sh
curl -s http://127.0.0.1:9999/api/sessions/ses_xxx/completion | jq
curl -s http://127.0.0.1:9999/api/sessions/ses_xxx/completion/markdown
curl -s -X POST http://127.0.0.1:9999/api/sessions/ses_xxx/completion/verify | jq
```

**Windows (PowerShell):**

```powershell
Invoke-RestMethod http://127.0.0.1:9999/api/sessions/ses_xxx/completion
Invoke-RestMethod http://127.0.0.1:9999/api/sessions/ses_xxx/completion/markdown
Invoke-RestMethod -Method Post http://127.0.0.1:9999/api/sessions/ses_xxx/completion/verify
```

![Pilot desktop completion card, passing verification checks, green Verified strip, and right-hand Changes inspector with unified diff](images/pilot-result-detail-desktop.png)
*Desktop completion & verification view showing the green completion card (`4/4` plan items, 3 edited files, 3 passing checks), `Verified` ledger strip, and right-hand Changes inspector displaying the 3-file list and syntax-highlighted unified diff for `TokenBucketLimiter.java`.*

---

## 2. Verification Policy-as-Code (`pilot.policy.yaml`)

Place `pilot.policy.yaml` (or `.pilot/policy.yaml`) at your workspace root:

```yaml
version: 1
checks:
  "src/**":
    - "mvn -q test"
  "docs/**":
    - "node scripts/check-doc-links.mjs"
  "*.sql":
    - "sqlfluff lint"
completion:
  require: all      # all (default) or any
  allowOverride: false
```

### Policy Semantics
- Any edit matching a glob pattern requires an exit-code `0` record for the corresponding command(s) during the run.
- `require: all` enforces every matched command; `any` requires at least one.
- `allowOverride: false` *(default)* blocks completion on missing checks (`VERIFICATION_FAILED`); malformed policy files **fail closed**.
- The coding workflow checks the current revision before delivery and reports outstanding requirements without looping on redundant post-green checks (`0/11` redundant re-runs in Dec 2026 V2 validation). When an optional host linter is unavailable, `LintGate` records a sanitized `> [!NOTE]` soft-pass rather than falsely blocking a verified run.
- Pilot evaluates the latest recorded result for each command. Skipping tests, enumerating tests without executing them, stale Surefire XML reports from prior commands, or selecting a narrow subset cannot satisfy a full test command rule. Declaring a command in `pilot.policy.yaml` never executes it automatically—only results recorded through Pilot's `run_command` tool count.

---

## 3. Task Capsules (Session Handoff)

Hand off an in-progress or completed task to another session, model, or teammate:

**macOS / Linux:**

```sh
# Export capsule
curl -s http://127.0.0.1:9999/api/sessions/ses_xxx/capsule > capsule.json

# Import into a target project (optional workspace override)
curl -s -X POST "http://127.0.0.1:9999/api/projects/prj_xxx/capsules?workspace=/path/to/repo" \
  -H 'Content-Type: application/json' --data-binary @capsule.json
```

**Windows (PowerShell):**

```powershell
Invoke-RestMethod http://127.0.0.1:9999/api/sessions/ses_xxx/capsule | ConvertTo-Json -Depth 20 | Set-Content capsule.json
Invoke-RestMethod -Method Post `
  -Uri "http://127.0.0.1:9999/api/projects/prj_xxx/capsules?workspace=C:\work\repo" `
  -ContentType "application/json" -InFile capsule.json
```

Importing creates a new session in `WAITING` state with the task contract, evidence, diffs, and next steps injected as context—**it never auto-applies diffs**, ensuring handoffs cannot bypass human approval. Treat exported capsules with the same confidentiality as source code.

---

## 4. Current Boundaries

- The **Deliverables / Work Products** inspector exposes UI actions for Completion Bundles and Capsule Export; Capsule Import is currently API-driven.
- Policies are workspace-scoped (no cross-branch inheritance), and capsule import does not merge Git histories.

---

## Related Documentation

- [Verification Approach](verification-approach.md) — Runtime-native `ValidationLedger`, host-side browser attribution, and `STALE` mechanics
- [API, Schemas & SDKs](api-and-sdk.md) — REST endpoints and OpenAPI contracts
- [User Guide](user-guide.md) — Work Products and Changes inspector workflow
- [Scope & Boundaries](scope.md) — Explicit verification non-coverage
