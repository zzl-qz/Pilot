# Pilot Documentation

[English](README.md) | [简体中文](zh-CN/README.md)

Pilot is a local-first AI software engineering workbench designed around **auditable verification, bounded execution, and durable recovery**. Your workspace, SQLite event ledger, file snapshots, and runtime boundaries stay on your machine across Web, Electron Desktop, CLI/Daemon, and Android Mobile surfaces.

---

## Choose Your Reading Path

Pick the track that matches what you want to accomplish—you do not need to read every document end to end.

| Persona | Recommended Sequence |
| --- | --- |
| **New Users** (first local trial) | [Getting Started](getting-started.md) → [User Guide](user-guide.md) → [Security & Privacy](security.md) → [Troubleshooting](troubleshooting.md) |
| **Power Users** (workflows, skills, browser) | [User Guide](user-guide.md) → [Skills, Rules & Slash Commands](skills-and-rules.md) → [Browser Automation & Ego Lite](browser-automation.md) → [Completion Bundles & Capsules](completion-capsule.md) |
| **Operators & Self-Hosters** (deployment, backups, mobile) | [Configuration Reference](configuration.md) → [Deployment & Operations](deployment-and-operations.md) → [Reliability & Recovery](reliability.md) → [Troubleshooting](troubleshooting.md) |
| **Extension & SDK Developers** (APIs, plugins, MCP) | [Architecture](architecture.md) → [API, Schemas & SDKs](api-and-sdk.md) → [Plugin Contracts](plugin-contracts.md) → [MCP Trust Model](design-mcp-trust.md) |
| **Security & Engineering Reviewers** (boundaries, evidence) | [Scope & Boundaries](scope.md) → [Security & Privacy](security.md) → [Windows Command Sandbox](windows-sandbox.md) → [Verification Approach](verification-approach.md) → [Benchmarks & Verification](benchmarks.md) |

---

## Documentation Catalog

### 1. Getting Started & Daily Use

| Document | Focus |
| --- | --- |
| [Getting Started](getting-started.md) | Prerequisites, cross-platform launch (`start.sh` / `start.cmd`), first workspace, model setup, and safe first-run defaults |
| [User Guide](user-guide.md) | Projects, sessions, `plan`/`act` modes, slash commands, queueing, approvals, checkpoints, preview, schedules, and voice input |
| [Configuration Reference](configuration.md) | `application.yaml` / `application-local.yaml`, complete environment variable reference, model providers, and `.pilot/` data layout |
| [Skills, Rules & Slash Commands](skills-and-rules.md) | `AGENTS.md`, `.pilot/rules`, 25 built-in skills, external user skill discovery, progressive disclosure, and custom skill authoring |
| [Browser Automation & Ego Lite](browser-automation.md) | Built-in Playwright Chromium, external Chrome CDP, `/ego-browser` Ego Lite bridge, Take Control, handoff, replays, and browser guardrails |
| [Glossary](glossary.md) | Canonical definitions of Pilot domain concepts (Session, Run, Validation Ledger, Completion Bundle, Task Capsule, Worktree, and more) |

### 2. Architecture, Security & Boundaries

| Document | Focus |
| --- | --- |
| [Architecture](architecture.md) | System topology, Maven/frontend/desktop/mobile module boundaries, event-sourced run lifecycle, context budget, and key invariants |
| [Scope & Boundaries](scope.md) | Target audience, explicit non-guarantees, and intentional non-coverage grounded in codebase trade-offs |
| [Security & Privacy](security.md) | Permission modes, `CommandRiskGuard`, OS sandboxes, browser privacy, `SecretScrubber`, data retention, and remote access boundaries |
| [MCP Trust Model](design-mcp-trust.md) | Startup configuration SHA-256 hashing, tool definition pinning (anti-rug-pull), anti-TOCTOU approval, and `READ_ONLY` semantics |
| [Windows Command Sandbox](windows-sandbox.md) | Fail-closed restricted-token + Low integrity model, `partial` enforcement disclosure, ACL repair/rollback, and 3-tier sandbox modes |

### 3. Verification, Reliability & Benchmarks

| Document | Focus |
| --- | --- |
| [Verification Approach](verification-approach.md) | Why runtime-native verification and fingerprint-bound `STALE` tracking differ from external check wrappers |
| [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) | Auditable completion exports, `pilot.policy.yaml` fail-closed rules, and safe cross-session/model handoff capsules |
| [Reliability: Persistence, Restart & Soak](reliability.md) | Automated durability tests, `SIGKILL` crash boundaries, `tools/soak-local.mjs`, and redacted diagnostic exports |
| [Benchmarks & Verification](benchmarks.md) | Reproducible container-isolated Multi-SWE-bench A/B results, `k=3` repeat consistency, and 0-token recovery smoke checks |
| [Code Index Evaluation](index-evaluation.md) | Synthetic 300-file and real-repository 2,839-file symbol indexing benchmarks, query latency, and current limits |
| [Engineering Maturity & Improvement Status](improvement-status.md) | Evidence-backed snapshot of completed hardening milestones, intentional deferrals, and reproduction commands |

### 4. Extensibility, Operations & Multi-Surface Clients

| Document | Focus |
| --- | --- |
| [API, Schemas & SDKs](api-and-sdk.md) | REST API, SSE cursor streaming, JSON-RPC 2.0 (`/api/rpc`), OpenAPI 3.1.0 & event schemas, generated TS/Python SDKs, and stdio plugins |
| [Plugin Contracts](plugin-contracts.md) | Versioned capability contracts (`Contracts.java`) for skills, hooks, and external plugins (`ext.plugin_host@1`) |
| [Deployment & Operations](deployment-and-operations.md) | Running Web, CLI/Daemon, Electron Desktop (`jlink` packaging), and Android Mobile; backups, offline restore/rollback, retention, and upgrades |
| [Mobile Approval End-to-End Demo](mobile-approval-demo.md) | Verifying remote approval attribution, disconnect reconciliation, and idempotent receipt guarantees |
| [Mobile-to-Host Latency Measurement](mobile-latency-measurement.md) | Comparing LAN direct, cross-network P2P, and iroh relay paths using the repeatable `--measure` harness |
| [Troubleshooting & FAQ](troubleshooting.md) | Diagnostic checklists and recovery playbooks for startup, models, sandboxes, browser/Ego Lite, mobile pairing, and storage |
| [Roadmap & Maturity Matrix](roadmap.md) | Subsystem maturity overview, completed architectural milestones, active engineering priorities, and known boundaries |

---

## Repository & Contributor Guides

If you are contributing code, building release packages, or exploring subsystem internals:

| Document | Purpose |
| --- | --- |
| [README.md](../README.md) · [README.zh-CN.md](../README.zh-CN.md) | Repository overview and quick start |
| [ONBOARDING.md](../ONBOARDING.md) | 15-minute contributor map: modules, core trace, and verification commands |
| [PROJECT_TECHNICAL_GUIDE.md](../PROJECT_TECHNICAL_GUIDE.md) | Deep subsystem walkthrough and source-reading roadmap |
| [ARCHITECTURE_DECISIONS.md](../ARCHITECTURE_DECISIONS.md) | Architecture Decision Records (ADRs) |
| `docs/README.md` *(local checkout only)* | Internal engineering specifications and mechanism docs (`docs/mechanisms/`, gitignored and not published on GitHub) |
| [SOURCE_ENVIRONMENT.md](../SOURCE_ENVIRONMENT.md) | Automatic Java 25 and Node.js 22 runtime provisioning |
| [CONTRIBUTING.md](../CONTRIBUTING.md) | Contribution workflow, verification gates, and cross-platform rules |
| [SECURITY.md](../SECURITY.md) | Private vulnerability disclosure policy |
| [Desktop Host Guide](../pilot-desktop/README.md) · [Release Packaging](../pilot-desktop/RELEASE_PACKAGING.md) | Electron host security, host verification, and `jlink` desktop bundles |
| [Android & Mobile Bridge](../pilot-mobile/README.md) | Android companion app (`0.2.7-preview`), iroh 1.1.0 bridge, and mobile build commands |
| [Archived Product Direction](archive/PRODUCT_DIRECTION.md) · [General Agent Workflow](archive/GENERAL_AGENT_WORKFLOW.md) | Historical product direction and workflow archive |

---

## Evaluation Artifacts & Conventions

- `evaluation/` stores automated evaluation harnesses and dated verification records, including the reproducible [Multi-SWE-bench suite](../evaluation/multi-swe-bench/README.md). Every record applies to a specific commit, model, and environment—always check dates, commit SHAs, and documented boundaries before generalizing.
- Build and verification commands match the repository scripts (`scripts/dev-verify.mjs`, `scripts/check-doc-links.mjs`) and [CI workflow](../.github/workflows/ci.yml).
- Screenshots in `docs-public/images/` are captured from deterministic Playwright regression scenarios against fixture APIs and do not represent live model runs.
