# 核心术语表

[English](../glossary.md) | [简体中文](glossary.md)

> 最后更新：2026-12-15

本文提供 Pilot 界面、API、Schema 与文档中高频领域概念的标准定义。

---

### A

- **Agent 循环（`AgentLoop`）**：位于 `pilot-core` 的核心执行状态机，负责统筹前置目标定位、模型流式请求、并行只读与受保护写工具调用、上下文预算治理、写后内联诊断以及收尾提醒。
- **审批协调器（`InMemoryApprovalBroker`）**：位于 `pilot-server` 的基于 `CompletableFuture` 的挂起同步组件。当工具需要人工审批（`approval.required`）时，挂起运行并向 Web / 桌面 / 移动端广播预览，待批准、拒绝或超时（`PILOT_AGENT_APPROVAL_TIMEOUT_SECONDS`，默认 300 秒）后立即唤醒。
- **助手消息块 v3（Assistant Message Blocks v3，`protocol=3`）**：类型化 SSE 分块流式格式（`assistant.block`、`assistant.block.preview`），支持块级搜索、书签与生成式 UI 沙箱卡片，同时向后兼容 v2 消费端。

### B

- **浏览器子代理（`browser_agent`）**：专用于网页任务的隔离子代理上下文，仅暴露浏览器动作——剥离 `evaluate`、文件系统与 Shell 工具——经 `BrowserRuntime` 路由至 `builtin`、`cdp` 或 `ego` 引擎，并记录宿主机侧保存与操作归因。

### C

- **检查点（Checkpoint）**：由 `.pilot/snapshots/` 中 Shadow Git 崩溃安全写前快照支撑的会话回退点。支持按**只撤代码**、**只撤对话**或**一起撤**三种范围回滚，并在写入前校验快照指纹链，拒绝静默覆盖外部手工修改。
- **命令风险守卫（`CommandRiskGuard`）**：确定性安全策略层，深度解析 Shell 命令（含嵌套壳包装），即使在 `AUTO` 档位下也对删根/家目录/工作区根/工作区外等灾难性删除实施不可绕过的硬阻断，并在 `AUTO_EDIT` / `ASK` 档位下拦截受保护分支强推与凭证外发。
- **完成凭证（Completion Bundle）**：可通过 JSON（`/api/sessions/{id}/completion`）与 Markdown（`/completion/markdown`）导出的交付凭证，汇集任务目标、验证结论（`VERIFIED`/`STALE`/`UNVERIFIED`）、命令退出码、文件 Diff、浏览器证据与工作区指纹。
- **收尾门禁（`CompletionGate`）**：可选的运行时门禁（默认关闭），在编码轮次宣称完成前核对计划项、改动后验证证据、`LintGate` 状态（含缺失 linter 软放行）以及 `pilot.policy.yaml` 策略要求。它只针对模型实际运行过的检查作反应；运行时不替模型执行隐藏的项目测试命令。
- **上下文预算（`ContextBudget`）**：结合 Token 与字符双护栏以及四层滞回阈值（`80% / 86% / 90% / 96%`）的上下文治理组件；80% 以下保持历史严格只追加以维持 Prompt Caching 热前缀，必要时触发本地抽取式或两段式压缩。
- **能力契约（`Contracts`）**：版本化能力标识（`<id>@<major>`，如 `tool.read_file@1`、`ext.plugin_host@1`），用于在不锁死核心版本号的前提下校验技能、钩子与外部插件的兼容性。

### D

- **Doro 任务工作台（`PetDoroWorkbench`）**：Web / 桌面界面中可选的交互式伴侣宠物与可执行迷你工作台，提供上下文感知快捷动作、斜杠命令自动补全、未读收件箱计数、定时任务概览与草稿随手记，不打断主对话线程。

### E

- **Ego Lite（`ego-browser` / `EgoBrowserBackend`）**：可选的本机外部浏览器引擎，通过 stdin JSON（`ego-bridge-template.mjs`）桥接，支持全局 `ego` 模式或单轮 `/ego-browser` 定向路由复用已登录浏览器会话，并在轮次结束时通过 `releaseTurnControl()` 自动交还控制权。
- **事件信封（`EventEnvelope`）**：广播至 SSE 之前先行写入 SQLite WAL 的不可变单调序号事件记录，支撑断线重连后的无漏无重游标重放。

### G

- **生成式 UI 沙箱（Generative UI Sandbox）**：在 `protocol=3` 助手消息块中内联渲染的隔离 HTML/SVG 沙箱卡片（上限 256 KB），用于承载可交互图表、数据可视化与界面原型，绝不暴露宿主工作台 DOM 权限。
- **目标模式（`/goal`）**：具备独立收尾验证与专用高水位熔断预算（`goal-max-*`）的多步自主执行模式。

### H

- **人工交接（Handoff）**：浏览器自动化遇到登录、MFA、人机验证（CAPTCHA）或支付页时的显式暂停机制，将控制权移交用户亲自操作，完成后经 `handoff/resume` 恢复。

### L

- **本地抽取式压缩（Local Extractive Compaction）**：面向 DeepSeek Flash/V4 自动启用的免密钥本地上下文压缩模式（其他模型亦可手动开启），规避调用独立摘要模型造成的 KV-Cache 断崖，同时完整保留当前激活的技能指令。

### M

- **MCP 信任模型（`McpTrustPolicy` / `McpTrustStore`）**：以密码学方式钉住规范化 MCP 启动配置哈希（`configHash`）与每个已观测工具定义哈希（`toolHash`）的审批策略，防范静默篡改（Rug-Pull）与 TOCTOU 攻击。
- **模型适配器（`ModelAdapter`）**：统一覆盖 12 家提供商（OpenAI/Codex、Anthropic、Gemini、DeepSeek、智谱/Z.ai GLM 及 Coding Plan，以及 Qwen、Kimi、OpenRouter、Groq、Mistral、MiniMax、xAI Grok）的协议适配层，支持历史推理重放与按端点隔离的 400/422 可选字段拒绝缓存。

### O

- **OS 命令沙箱（`OsSandbox`）**：面向 `run_command` 的操作系统级隔离包装（macOS Seatbelt 含 PTY 白名单、Linux bubblewrap 含 PTY 白名单，以及 Windows fail-closed 受限令牌 `partial` 隔离），受全局 / 项目 / 会话三层 `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS` 模式控制。

### P

- **权限模式（Permission Mode）**：控制会话内工具授权策略的四档模式：`READ_ONLY`、`ASK`、`AUTO_EDIT` 与 `AUTO`（默认；常规编辑与命令与 Full Access 对齐，但仍强制执行不可绕过的 `CommandRiskGuard` 硬红线与当前 OS 沙箱边界）。
- **`plan` / `act` 模式**：按单条消息生效的执行模式切换（`Shift+Tab`）。`plan` 在工具装配层剥离写入与副作用工具并强制 `READ_ONLY`；`act` 在当前权限与沙箱边界内允许编辑与交互。
- **验证策略即代码（`pilot.policy.yaml`）**：工作区根目录 YAML 文件，将文件 Glob 映射为完成前必须退出码为 `0` 的必跑命令，并按 fail-closed 方式校验。
- **前置定位器（`PreFlightLocator`）**：0-Token 本机文件与 i18n 文案定位组件（实测耗时 `0–7 ms`），在首轮模型请求前即锁定候选源码文件。
- **项目（Project）**：Pilot 中的顶层工作区容器，最多绑定 12 个本地目录，记录初始 Git 基线，并可覆盖全局安全与沙箱预设。

### R

- **运行（Run）**：会话内的一次执行轮次（或续跑分段），拥有唯一 `runId`，推送从 `run.started` 到 `run.completed` / `run.failed` / `run.cancelled` / `run.ended` 的完整生命周期事件。

### S

- **全链路脱敏器（`SecretScrubber`）**：统一脱敏工具，在日志、错误摘要、请求落盘与诊断导出中遮蔽令牌、常见 API Key 前缀、PEM 私钥与 URL 内嵌口令。
- **会话（Session）**：隶属于项目的持久化对话与执行线程，独立拥有有序 SQLite 事件日志、消息队列、检查点、验证记录及可选会话级沙箱覆盖。
- **技能（`SKILL.md`）**：基于文件的工程流程提示词包（可附带 `references/` 与 `scripts/`），按 `PROJECT > USER（Pilot + 外部兼容） > BUILTIN` 优先级发现，并采用三级渐进式披露加载。
- **子代理（Subagent）**：用于专项协作的有界子智能体（如 `explorer`、`reviewer`、`verifier`、`browser_agent`、`/teamwork`、`/swarm`），受硬上限约束：最大深度 3、单次 18 步、每轮最多派生 6 个、最大并发 4 个。

### T

- **停止控制（Take Control）**：浏览器面板中的即时人工抢占按钮（`POST /api/sessions/{id}/browser/stop-control`），可在毫秒级中止自动化并锁定控制权，直至用户显式恢复。
- **任务胶囊（Task Capsule）**：可导出的 JSON 任务交接包（`/api/sessions/{id}/capsule`），包含任务契约、验证证据、文件 Diff 与下一步建议；导入后创建 `WAITING` 状态会话且绝不自动应用 Diff。

### V

- **验证账本（`ValidationLedger`）**：运行时原生证据账本，记录校验命令、退出码与 `WorkspaceFingerprint` 哈希，使 Web、桌面端与移动端展示完全一致的验证结论（`VERIFIED`、`STALE`、`UNVERIFIED`、`FAILED`）。

### W

- **成果交付物（Work Product）**：会话内生成并追踪的结构化交付物（如报告、DOCX / XLSX / PPTX / PDF 文件、完成凭证），经由 `WorkProductService` 与验证证据绑定。
- **Git 工作树（Worktree）**：由 `.pilot/worktrees/` 托管的隔离 Git 工作区，供多智能体并行修改代码而不污染主工作目录，完成后经显式三方合并交回。

---

## 相关文档

- [Pilot 文档中心](README.md) — 角色阅读路线与完整目录
- [系统架构概览](architecture.md) — 各组件在运行时的协作关系
- [技能、规则与斜杠命令](skills-and-rules.md) — 技能、规则与斜杠模式详解
- [与验证类工具的差异](verification-approach.md) — 深入理解 `ValidationLedger` 与 `STALE` 追踪机制
