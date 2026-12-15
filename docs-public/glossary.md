# Glossary

[English](glossary.md) | [简体中文](zh-CN/glossary.md)

> Last updated: 2026-12-15

Canonical definitions of domain concepts used across Pilot's UI, APIs, schemas, and documentation.

---

### A

- **Agent Loop (`AgentLoop`)**: Core execution state machine in `pilot-core` that coordinates pre-flight target localization, model requests, parallel read-only / guarded write tool calls, context budget checks, and completion gates.
- **Approval Broker (`InMemoryApprovalBroker`)**: Future-based synchronization mechanism in `pilot-server` that pauses a run when a tool requires user approval (`approval.required`), streams the preview across Web/Desktop/Mobile, and resumes once approved, rejected, or timed out (`PILOT_AGENT_APPROVAL_TIMEOUT_SECONDS`, default 300s).

### B

- **Browser Subagent (`browser_agent`)**: Isolated subagent context dedicated to web tasks. It exposes browser actions only—with `evaluate`, filesystem, and shell tools stripped—and routes through `BrowserRuntime` (`builtin`, `cdp`, or `ego`).

### C

- **Checkpoint**: A reversible point in a session backed by pre-write file snapshots in `.pilot/snapshots/`. Supports rewinding **code only**, **conversation only**, or **both**, validating snapshot fingerprint chains so conflicting external edits are not silently overwritten.
- **Command Risk Guard (`CommandRiskGuard`)**: Deterministic policy layer inspecting shell commands (including nested shell wrappers) to hard-block catastrophic deletions and enforce mandatory confirmation on protected-branch force-pushes and credential exfiltration.
- **Completion Bundle**: Machine-readable JSON (`/api/sessions/{id}/completion`) and Markdown (`/completion/markdown`) artifact packaging a session's goal, verification verdict (`VERIFIED`/`STALE`/`UNVERIFIED`), command exit codes, diffs, browser evidence, and workspace fingerprints.
- **Completion Gate (`CompletionGate`)**: Runtime gate checking plan items, post-edit verification evidence, and `pilot.policy.yaml` requirements before a coding turn may finish.
- **Context Budget (`ContextBudget`)**: Dual token-and-character manager with 4-tier hysteresis (`80% / 86% / 90% / 96%`) that keeps history append-only below 80% to preserve Prompt Caching prefixes and triggers two-stage compaction when needed.
- **Contract (`Contracts`)**: Versioned capability identifier (`<id>@<major>`, e.g., `tool.read_file@1`, `ext.plugin_host@1`) used to verify skill, hook, and external plugin compatibility without pinning core release versions.

### E

- **Ego Lite (`ego-browser` / `EgoBrowserBackend`)**: Optional external browser engine bridged over stdin JSON (`ego-bridge-template.mjs`), enabling reuse of logged-in browser profiles and human collaboration via global `ego` mode or per-turn `/ego-browser` routing with automatic `releaseTurnControl()`.
- **Event Envelope (`EventEnvelope`)**: Immutable, monotonically sequenced record persisted in SQLite WAL before SSE broadcast, enabling gap-free cursor replay on reconnect.

### G

- **Goal Mode (`/goal`)**: Autonomous multi-step execution mode with independent completion verification and dedicated accident circuit-breaker budgets (`goal-max-*`).

### H

- **Handoff**: Explicit pause in browser automation handing control of a login, MFA, CAPTCHA, or payment page to the human user, followed by explicit resume (`handoff/resume`) once completed.

### M

- **MCP Trust (`McpTrustPolicy` / `McpTrustStore`)**: Cryptographic approval policy that pins `SHA-256` hashes of normalized MCP startup configs (`configHash`) and every observed tool definition (`toolHash`) to block silent rug-pull and TOCTOU attacks.

### O

- **OS Sandbox (`OsSandbox`)**: Platform execution wrapper for `run_command` using macOS Seatbelt, Linux bubblewrap, or Windows fail-closed restricted tokens (`partial` enforcement), controlled by 3-tier `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS` sandbox modes.

### P

- **Permission Mode**: Session-level approval tier governing tool execution: `READ_ONLY`, `ASK`, `AUTO_EDIT`, or `AUTO` (default; still bound by hard redlines and high-risk confirmations).
- **`plan` / `act` Mode**: Per-message execution toggle (`Shift+Tab`). `plan` strips write/side-effect tools at assembly time and enforces `READ_ONLY`; `act` allows workspace edits and interactive actions under active permission/sandbox rules.
- **Policy-as-Code (`pilot.policy.yaml`)**: Workspace-root YAML file mapping file globs to mandatory exit-code `0` verification commands evaluated fail-closed at completion.
- **Project**: Top-level workspace container in Pilot binding up to 12 local directories, tracking an initial Git baseline, and optionally overriding global security/sandbox presets.

### R

- **Run**: A single execution turn (or resumed segment) inside a Session, identified by a unique `runId`, streaming lifecycle events from `run.started` through `run.completed` / `run.failed` / `run.cancelled` / `run.ended`.

### S

- **Secret Scrubber (`SecretScrubber`)**: Unified redaction utility masking tokens, API key prefixes, PEM keys, and embedded URL credentials across logs, errors, request dumps, and diagnostic exports.
- **Session**: Persistent conversation and execution thread belonging to a Project, owning an ordered SQLite event log, message queue, checkpoints, validation records, and optional session-level sandbox override.
- **Skill (`SKILL.md`)**: File-based prompt workflow bundle with optional `references/` and `scripts/`, discovered across `PROJECT > USER (Pilot + compat) > BUILTIN` scopes and loaded via 3-level progressive disclosure.
- **Subagent**: Bounded child agent spawned for specialized work (e.g., `explorer`, `reviewer`, `verifier`, `browser_agent`, `/teamwork`, `/swarm`), capped at depth 3, 18 steps, 6 spawns/run, and 4 concurrent instances.

### T

- **Take Control**: Instant user preemption button in the Browser panel (`POST /api/sessions/{id}/browser/stop-control`) that halts active browser automation in milliseconds and locks control until explicitly resumed.
- **Task Capsule**: Exportable JSON handoff package (`/api/sessions/{id}/capsule`) containing task contract, verification evidence, diffs, and next steps; importing creates a `WAITING` session without auto-applying diffs.

### V

- **Validation Ledger (`ValidationLedger`)**: Runtime-native store recording command checks, exit codes, and `WorkspaceFingerprint` hashes so verification verdicts (`VERIFIED`, `STALE`, `UNVERIFIED`, `FAILED`) stay consistent across Web, Desktop, and Mobile.

### W

- **Work Product**: Structured deliverable generated and tracked in a session (e.g., reports, DOCX/XLSX/PPTX/PDF files, completion bundles) bound to verification evidence via `WorkProductService`.
- **Worktree (Git Worktree)**: Isolated Git working tree managed under `.pilot/worktrees/` allowing parallel multi-agent edits without polluting the user's primary working directory until explicit three-way merge handback.

---

## Related Documentation

- [Pilot Documentation Portal](README.md) — Reading paths and complete catalog
- [Architecture](architecture.md) — How these components interact at runtime
- [Skills, Rules & Slash Commands](skills-and-rules.md) — Skills, rules, and slash modes in detail
- [Verification Approach](verification-approach.md) — Deep dive into `ValidationLedger` and `STALE` tracking
