# Pilot Documentation

[English](README.md) | [简体中文](zh-CN/README.md)

> Last updated: 2026-12-15

Pilot is a local-first AI software engineering workbench designed around **auditable verification, bounded execution, and durable recovery**. Your workspace, SQLite WAL event ledger, Shadow Git snapshots, and runtime boundaries stay on your machine across Web, Electron Desktop, Headless CLI/Daemon, ACP Bridge, and Android Mobile surfaces.

---

## Visual Tour (Dec 2026 Workbench)

![Pilot dark desktop workbench with verified Work Product inspector and green verification strip](images/pilot-work-product-desktop.png)
*Dark-theme Wave 4 desktop workbench: multi-project sidebar with single-row status rings & timestamps, completed turn verification strip, and right-hand Work Products inspector showing a verified markdown acceptance report.*

![Pilot light desktop workbench with active streaming agent run, table, code block, and status bar](images/pilot-workbench-light-desktop.png)
*Light-theme daytime workbench: active streaming turn with structured markdown metrics table, syntax-highlighted TypeScript code block with CopyButton, edited-files strip, and bottom sandbox/model/budget status bar.*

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
| [Getting Started](getting-started.md) | Prerequisites, cross-platform launch (`start.sh` / `start.cmd`), 12-provider model setup, safe first-run walkthrough, and local defaults |
| [User Guide](user-guide.md) | Projects, Antigravity/Codex sidebar states, Doro task workbench, Wave 4 UI & Generative UI cards, `plan`/`act` modes, composer chips, `write_file`/checkpoints, schedules, and voice input |
| [Configuration Reference](configuration.md) | `application.yaml` / `application-local.yaml`, complete environment variable reference, 12-provider model endpoints, and `.pilot/` data layout |
| [Skills, Rules & Slash Commands](skills-and-rules.md) | `AGENTS.md`, `.pilot/rules`, 25 built-in skills, external user skill discovery, progressive disclosure, `/<name>` fallback, and custom skill authoring |
| [Browser Automation & Ego Lite](browser-automation.md) | Built-in Playwright Chromium (3-anchor v2, ARIA masking, network mock), external Chrome CDP, `/ego-browser` Ego Lite bridge, Take Control, handoff, and replays |
| [Glossary](glossary.md) | Canonical definitions of Pilot domain concepts (Session, Run, Assistant Message Blocks v3, Local Extractive Compaction, Validation Ledger, Doro Workbench, and more) |

### 2. Architecture, Security & Boundaries

| Document | Focus |
| --- | --- |
| [Architecture](architecture.md) | System topology, Maven/frontend/desktop/mobile module boundaries, SSE v3 (`protocol=3`), 12-provider `ModelAdapter`, context compaction, and key invariants |
| [Scope & Boundaries](scope.md) | Target audience, explicit non-guarantees, and intentional non-coverage grounded in codebase trade-offs |
| [Security & Privacy](security.md) | Permission modes (`AUTO` / `AUTO_EDIT` / `ASK` / `READ_ONLY`), `CommandRiskGuard`, OS sandboxes, browser privacy, `SecretScrubber`, retention, and remote access |
| [MCP Trust Model](design-mcp-trust.md) | Startup configuration SHA-256 hashing, tool definition pinning (anti-rug-pull), anti-TOCTOU approval, and `READ_ONLY` semantics |
| [Windows Command Sandbox](windows-sandbox.md) | Fail-closed restricted-token + Low integrity model, `partial` enforcement disclosure, shared-cache SID speedup, ACL repair/rollback, and 3-tier sandbox modes |

### 3. Verification, Reliability & Benchmarks

| Document | Focus |
| --- | --- |
| [Verification Approach](verification-approach.md) | Runtime-native verification, fingerprint-bound `STALE` tracking, host-side browser save attribution, and multi-ecosystem closing discipline |
| [Completion Bundles, Policy-as-Code & Task Capsules](completion-capsule.md) | Auditable completion exports, `pilot.policy.yaml` fail-closed rules, unified diff inspection, and safe cross-session/model handoff capsules |
| [Reliability: Persistence, Restart & Soak](reliability.md) | Automated durability tests, Dec 12 104-point reliability audit, `SIGKILL` crash boundaries, `verify-model-continuity.mjs`, `tools/soak-local.mjs`, and redacted diagnostic exports |
| [Benchmarks & Verification](benchmarks.md) | Dec 2026 Flash V0→V1→V2 kernel/KV-cache A/B, Wave 4 Visual QA (`APPROVE`), Local Context & Model Adaptation trials, plus Nov 27 Multi-SWE-bench-flash baseline |
| [Code Index & Localization Evaluation](index-evaluation.md) | Synthetic 300-file & real-repo 2,839-file `CodeIndex` benchmarks, `PreFlightLocator` (`0–7 ms`), `InlineCodeDiagnostics`, and LSP 3.17 / `RepoMap` |
| [Engineering Maturity & Improvement Status](improvement-status.md) | Dec 2026 evidence-backed ledger of completed hardening & build-gate milestones, intentional deferrals, and reproduction commands |

### 4. Extensibility, Operations & Multi-Surface Clients

| Document | Focus |
| --- | --- |
| [API, Schemas & SDKs](api-and-sdk.md) | REST API, SSE v3 (`protocol=3`) cursor streaming, JSON-RPC 2.0 (`/api/rpc`), Headless CLI (`exec / -p`), ACP bridge, OpenAPI/event schemas, TS/Python SDKs, and stdio plugins |
| [Plugin Contracts](plugin-contracts.md) | Versioned capability contracts (`Contracts.java`) for skills, hooks, and external plugins (`ext.plugin_host@1`) |
| [Deployment & Operations](deployment-and-operations.md) | Running Web, Headless CLI/Daemon, Electron Desktop (`jlink` packaging), Android Mobile, schedules, backups, offline restore/rollback, retention, and upgrades |
| [Mobile Approval End-to-End Demo](mobile-approval-demo.md) | Verifying remote approval attribution, disconnect reconciliation, dark/light mobile inbox views, and idempotent receipt guarantees |
| [Mobile-to-Host Latency Measurement](mobile-latency-measurement.md) | Comparing LAN direct, cross-network P2P, and iroh relay paths using the repeatable `--measure` harness |
| [Troubleshooting & FAQ](troubleshooting.md) | Diagnostic checklists and recovery playbooks for startup, models, sandboxes, browser/Ego Lite, mobile pairing, and storage |
| [Roadmap & Maturity Matrix](roadmap.md) | Dec 2026 subsystem maturity overview, completed architectural milestones, active engineering priorities, and known boundaries |

---

## Repository & Contributor Guides

If you are contributing code, building release packages, or exploring subsystem internals:

| Document | Purpose |
| --- | --- |
| [README.md](../README.md) · [README.zh-CN.md](../README.zh-CN.md) | Repository overview, Dec 2026 showcase gallery, and quick start |
| [ONBOARDING.md](../ONBOARDING.md) | 15-minute contributor map: modules, core trace, and verification commands |
| [PROJECT_TECHNICAL_GUIDE.md](../PROJECT_TECHNICAL_GUIDE.md) | Deep subsystem walkthrough and source-reading roadmap |
| [ARCHITECTURE_DECISIONS.md](../ARCHITECTURE_DECISIONS.md) | Architecture Decision Records (ADRs) |
| `docs/README.md` *(local checkout only)* | Internal engineering specifications and mechanism docs (`docs/mechanisms/`, gitignored and not published on GitHub) |
| [SOURCE_ENVIRONMENT.md](../SOURCE_ENVIRONMENT.md) | Automatic Java 25 and Node.js 22 runtime provisioning |
| [CONTRIBUTING.md](../CONTRIBUTING.md) | Contribution workflow, verification gates, and cross-platform rules |
| [SECURITY.md](../SECURITY.md) | Private vulnerability disclosure policy |
| [Desktop Host Guide](../pilot-desktop-tauri/README.md) · [Release Packaging](../scripts/package-desktop-release.mjs) | Tauri v2 host security, host verification, and `jlink` desktop bundles |
| [Android & Mobile Bridge](../pilot-mobile/README.md) | Android companion app (`0.2.7-preview`), iroh 1.1.0 bridge, and mobile build commands |
| [Archived Product Direction](archive/PRODUCT_DIRECTION.md) · [General Agent Workflow](archive/GENERAL_AGENT_WORKFLOW.md) | Historical product direction and workflow archive |

---

## Evaluation Artifacts & Conventions

- `evaluation/` stores automated evaluation harnesses and dated verification records, including the Dec 2026 [Flash V2 report](../evaluation/V2_FINAL_FLASH_2026-12-08.md), [Wave 4 Visual QA](../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md), [Local Context trials](../evaluation/LOCAL_CONTEXT_2026-12-12.md), [Model Adaptation audit](../evaluation/MODEL_ADAPTATION_2026-12-12.md), [Local Agent Quality audit](../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md), and the reproducible [Multi-SWE-bench suite](../evaluation/multi-swe-bench/README.md). Every record applies to a specific commit, model, and environment—always check dates, commit SHAs, and documented boundaries before generalizing.
- Build and verification commands match the repository scripts (`scripts/dev-verify.mjs`, `scripts/check-doc-links.mjs`) and [CI workflow](../.github/workflows/ci.yml).
- Screenshots in `docs-public/images/` are Retina (`@2x`) captures rendered directly from the current December 2026 `pilot-web/frontend` workbench against sanitized demo fixtures (no private paths, live keys, or live model runs).
