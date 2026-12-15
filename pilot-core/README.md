# pilot-core

> Framework-free Java 25 agent execution engine (`com.pilot:pilot-core`): decision loop, context compaction, workspace tools, OS sandboxes, code indexing, MCP trust, verification gates, and 25 built-in skills.

[← Repository Root](../README.md) · [Onboarding Map](../ONBOARDING.md) · [Architecture](../docs-public/architecture.md) · [Security & Privacy](../docs-public/security.md)

---

## Responsibility

`pilot-core` implements Pilot's pure-Java agent harness with **zero Spring Boot dependencies**, depending only on `pilot-kit` and focused libraries (`snakeyaml`, `java-diff-utils`, `poi-ooxml`, `pdfbox`, `jackson-databind`, `slf4j-api`). Keeping the core engine decoupled from web/database frameworks ensures deterministic unit testing and strict separation of runtime invariants from transport concerns.

## Directory & Package Layout

```text
pilot-core/
├── src/main/java/com/pilot/core/
│   ├── approval/         Approval request/decision models
│   ├── block/            Structured assistant message blocks
│   ├── browser/          Browser abstraction, policies & observation types
│   ├── config/           Core configuration value objects
│   ├── contract/         Completion contracts & policy definitions
│   ├── coordination/     Multi-agent coordination & messaging primitives
│   ├── edit/             Anchored/transactional edits & unified diff support
│   ├── event/            Canonical event model & serialization types
│   ├── exec/             OsSandbox (Seatbelt / bubblewrap / Windows runner), ProcessSupport
│   ├── flow/             Execution flow & workflow state helpers
│   ├── hook/             Lifecycle hooks
│   ├── http/             Restricted HTTP fetch utilities
│   ├── index/            Incremental CodeIndex & CodeGraph (Java/TS/Python)
│   ├── ledger/           Validation & execution evidence ledgers
│   ├── lint/             LintGate & project lint runners
│   ├── loop/             AgentLoop, ContextCompactor, CompletionGate, ToolTurn, RunFinisher
│   ├── mcp/              MCP stdio client, SHA-256 trust pinning, content limits & permissions
│   ├── memory/           Working memory & MEMORY.md abstractions
│   ├── message/          Conversation messages & history structures
│   ├── model/            Multi-protocol ModelClient (OpenAI Chat/Responses, Anthropic, Gemini)
│   ├── multi/            Subagent role definitions & delegation contracts
│   ├── nativebridge/     JDK 25 FFM & pilot-exec native acceleration bridges (with pure-Java fallbacks)
│   ├── permission/       PermissionMode, PolicyPermissionGate, SensitiveFileGuard
│   ├── plan/             Task plan structures
│   ├── plugin/           Plugin contract integration
│   ├── project/          Repository brief & workspace metadata
│   ├── prompt/           Prompt library & prefix-cache-stable assembly
│   ├── quality/          Adversarial review & quality evidence helpers
│   ├── runtime/          RuntimeEnvironment, bootstrap/SourceEnvironment, SecretScrubber
│   ├── session/          Session domain models & repository interfaces
│   ├── skill/            SkillCatalog & progressive-disclosure skill loader
│   ├── tool/             Built-in tools (file/, command/CommandRiskGuard, search, patch, etc.)
│   ├── trace/            Run tracing & diagnostic records
│   ├── util/             Shared core utilities (EditableText, ExecutablePath, FileTrees)
│   ├── verify/           VerifyCoordinator & test adapters (Maven Surefire, Node, generic)
│   └── workspace/        PathValidator, RealPaths & AgentScope boundary enforcement
└── src/main/resources/
    ├── agents/           Built-in subagent role definitions
    ├── bootstrap/        Pinned private runtime manifest (runtime.properties with SHA-256)
    ├── browser/          Browser sidecar scripts & unified browser-policy.mjs
    ├── prompts/          System & mode prompt templates
    └── skills/           25 built-in skills registered in index.txt (incl. ego-browser, human-craft, swarm)
```

## Key Entry Points

- **Agent Loop**: `com.pilot.core.loop.AgentLoop`, `ContextCompactor`, `CompletionGate`
- **Safety & Sandboxing**: `com.pilot.core.exec.OsSandbox`, `com.pilot.core.workspace.PathValidator`, `com.pilot.core.tool.command.CommandRiskGuard`, `com.pilot.core.permission.PolicyPermissionGate`
- **Verification & Quality**: `com.pilot.core.verify.VerifyCoordinator`, `com.pilot.core.lint.LintGate`
- **Skills & Bootstrap**: `com.pilot.core.skill.SkillCatalog`, `com.pilot.core.runtime.bootstrap.SourceEnvironment`

## Build & Test Commands

Run from the repository root (requires JDK 25):

```sh
# macOS / Linux
sh mvnw -B -ntp -pl pilot-core -am test
sh mvnw -B -ntp -pl pilot-core -Dtest=SkillCatalogTest,PromptPrefixByteStabilityTest test
sh mvnw -B -ntp -pl pilot-kit,pilot-core spotless:check checkstyle:check

# Windows (PowerShell)
.\mvnw.cmd -B -ntp -pl pilot-core -am test
```

## Related Documentation

- [Architecture Overview](../docs-public/architecture.md)
- [Skills & Rules](../docs-public/skills-and-rules.md)
- [MCP Trust Model](../docs-public/design-mcp-trust.md)
- [Windows Sandbox](../docs-public/windows-sandbox.md)
- [Verification Approach](../docs-public/verification-approach.md)
- [Source Environment Provisioning](../SOURCE_ENVIRONMENT.md)
