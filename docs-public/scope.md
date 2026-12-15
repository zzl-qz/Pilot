# Scope & Boundaries

[English](scope.md) | [简体中文](zh-CN/scope.md)

> Last updated: 2026-12-15

This document answers one direct question: **what Pilot intentionally does NOT do.** Every boundary below reflects an architectural trade-off grounded in the real codebase rather than marketing disclaimers.

---

## 1. Target Audience

Pilot is built for **solo builders, students, indie developers, and independent engineers** who want a local-first AI workbench that keeps an auditable ledger of every change, command, and check—rather than asking them to blindly trust "Done!".

Pilot intentionally excludes:

| Out of Scope | Rationale |
| --- | --- |
| **Enterprise multi-user platforms** | Enterprise teams already rely on centralized PR review, RBAC, SSO, and compliance pipelines. Pilot does not implement multi-user accounts, RBAC, or tenant isolation. |
| **Zero-code hosted SaaS** | Verification depends on real workspaces, local build/test toolchains, and inspectable artifacts rather than a hosted zero-setup web app. |

---

## 2. Explicit Non-Guarantees

| Non-Guarantee | Grounding in Codebase |
| --- | --- |
| **Not smarter than your underlying model** | Reasoning quality comes from your configured model endpoint. Pilot's value is harness discipline, bounded safety, durable recovery, and turning completion claims into verifiable facts. |
| **Not a multi-tenant VM sandbox** | macOS Seatbelt and Linux bubblewrap isolate filesystem writes by default, and Windows uses a fail-closed restricted-token + Low integrity runner (`partial` enforcement). Local OS sandboxes do **not** replace VMs, containers, or dedicated OS user accounts. |
| **Windows sandbox is `partial`, not `full`** | The Windows restricted-token runner restricts writes (`WORKSPACE_WRITE` / `READ_ONLY`) while leaving reads and network unrestricted, and NTFS hard links remain a known OS boundary. `/api/health` explicitly reports `enforcement: "partial"`. See [Windows Command Sandbox](windows-sandbox.md). |
| **Office generation ≠ Microsoft Office layout parity** | Built-in preview and the `office` tool (`poi-ooxml`, `pdfbox`) produce and inspect structured DOCX/XLSX/PPTX/PDF deliverables, not VBA macros or pixel-identical Office layouts. |
| **No multi-tenant remote collaboration** | `PILOT_SECURITY_MODE=token` validates a single shared bearer token without per-user, per-role, or per-session authorization. See [Security & Privacy](security.md#6-remote-access). |
| **No unsupervised irreversible external actions** | Payment/checkout pages, CAPTCHA/anti-bot gates, and `CommandRiskGuard` hard redlines (root/home/workspace/out-of-workspace destructive deletes) always block or hand off to a human rather than executing autonomously. *(In `AUTO` mode, routine commands such as `git push` run automatically under active OS sandbox boundaries; use `AUTO_EDIT` or `ASK` when you want per-command confirmation.)* |
| **No background push notifications on Android** | The Android companion (`0.2.7-preview`) syncs state when foregrounded and does not implement background OS push notifications; iOS is not currently in scope. |
| **Provider adapter coverage ≠ live billing trials** | Pilot's unified 12-provider `ModelAdapter` is verified via wire/adapter/loopback continuity tests (`56/56` + 94-request replay); live commercial account billing trials are not guaranteed for every third-party Chat provider. |

---

## 3. Explicit Non-Coverage

- **Verification only covers runtime-tracked artifacts**: Edits performed outside Pilot's file tools (inside shell commands, external editors, or manual tweaks) are never silently claimed as verified. Any change to a tracked file invalidates prior verification (`STALE`).
- **No blind replay of historical commands**: `ValidationLedger` stores command records, exit codes, and workspace fingerprints rather than blindly re-running arbitrary historical shell commands during `POST /api/sessions/{id}/completion/verify`.
- **Single-machine coordination**: Workspace directory leases, SQLite event storage, and scheduled tasks operate on one local machine with no distributed cluster coordinator.
- **Orphaned child processes & mid-merge `SIGKILL`**: On hard kill of a command owner process, Pilot marks the task `INTERRUPTED` and records its PID without signaling unowned PIDs (to avoid PID reuse hazards). On `SIGKILL` mid-worktree merge, partial writes are not silently rolled back or retried. See [Reliability](reliability.md).

---

## Related Documentation

- [Security & Privacy](security.md) — Permission tiers, sandboxes, browser privacy, and remote access rules
- [Windows Command Sandbox](windows-sandbox.md) — Detailed `partial` enforcement boundaries and ACL repair
- [Verification Approach](verification-approach.md) — How runtime-native verification works
- [Reliability: Persistence, Restart & Soak](reliability.md) — Crash boundaries and automated durability evidence
- [Roadmap & Maturity Matrix](roadmap.md) — Current maturity by subsystem and deferred milestones
