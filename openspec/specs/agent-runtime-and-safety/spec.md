# Agent 运行时与安全执行

## Purpose

定义 Pilot 核心编码代理的执行循环、KV-Cache 安全上下文压缩、行指纹原子编辑事务、三平台操作系统沙箱、权限与 Guardian 审批链路、Rust Shell AST 安全检查，以及多子代理、技能与 MCP 扩展的运行边界。

## Requirements

### Requirement: AgentLoop 主循环与 KV-Cache 安全四层上下文压缩

`AgentLoop` MUST 协同 `ToolTurn`、`RunFinisher` 与 `RunLedger` 按步推进工具调用与 `/goal` 长任务；当上下文逼近预算时，`ContextCompactor` MUST 依序执行「占位符化 → 首尾截断 → 交接摘要 → 硬裁剪」四层压缩，并保持首轮 system 提示词冻结、延迟工具末尾追加与摘要调用 `toolsDisabled=true`。

#### Scenario: 长会话触发分层压缩并保持 KV-Cache 前缀稳定

- **WHEN** 会话上下文超过目标预算且存在大量早期工具输出
- **THEN** `ContextCompactor` SHALL 优先对窗口外工具结果执行零模型成本的占位符化与首尾截断，必要时才调用 `toolsDisabled=true` 的交接摘要
- **AND** `AgentLoop` SHALL NOT 改写首轮已冻结的 system 提示词或打乱已激活工具前缀顺序

#### Scenario: 模型自主验证与脏状态追踪

- **WHEN** 模型在默认生产装配中通过普通命令工具完成构建或测试验证，随后再次修改工作区源码
- **THEN** 运行时 SHALL 记录工具返回的真实退出码与验证结果，并在后续写盘后自动将已验证状态标脏
- **AND** 默认生产链路 SHALL NOT 隐式挂载 `IndependentVerificationGate` 替模型执行隐藏全仓测试

### Requirement: 行锚定补丁与跨文件 SHA-256 原子编辑事务

文件编辑工具 MUST 支持基于 2 位内容短哈希行锚点的 `AnchoredPatch`，多文件修改 MUST 通过零 `ThreadLocal` 的显式 `EditTransaction` 在内存完成预演、哈希冲突校验后原子落盘并保留可回滚快照。

#### Scenario: 多文件事务中途冲突时保持工作区无脏盘

- **WHEN** `EditTransaction` 在预演或落盘阶段检测到目标文件 SHA-256 与读取基线不匹配或补丁锚点失效
- **THEN** 事务 SHALL 中止提交并拒绝写入任何半成品文件
- **AND** 事务 SHALL 返回包含冲突文件路径与期望状态的明确诊断信息

### Requirement: 三平台 OS 进程沙箱与拒绝短路

命令执行沙箱 `OsSandbox` MUST 按宿主操作系统启用原生隔离：macOS 使用 Seatbelt（`pilot-exec` / `sandbox-exec`），Linux 使用 `bubblewrap`（`bwrap`），Windows 使用受限令牌运行器 `pilot-sandbox.exe`；沙箱 MUST 拒绝工作区外写入、锁定 `.git` 敏感元数据与 `.pilot`/`.mcp.json` 为只读并屏蔽宿主凭据目录。

#### Scenario: 命令尝试写入工作区外或访问敏感凭据被拦截

- **WHEN** 沙箱模式下执行的子进程尝试修改工作区外路径、改写 `.git/hooks` 或读取 `~/.ssh` / `~/.aws` 等宿主敏感目录
- **THEN** 当前平台的 OS 沙箱 SHALL 在操作系统层拒绝该调用并返回非零退出状态

#### Scenario: 连续沙箱拒绝触发短路止损

- **WHEN** 同一运行中命令因沙箱权限边界被连续拒绝达到 `RuntimeGuidance.SandboxDenialTracker` 阈值
- **THEN** `ToolExecutor` 与 `AgentLoop` SHALL 触发沙箱拒绝短路机制并提示模型调整方案或向用户请求显式授权，避免无休止重试

### Requirement: 权限规则、Guardian 审批与 Rust Shell AST 检查

所有高风险工具与命令调用 MUST 先经过 `PermissionRules`（deny / ask / allow，IO 由 `PermissionRuleStore` 隔离）与 Rust `pilot-shell` Tree-sitter AST 结构化分析；命中审批策略时 MUST 经 `ApprovalBroker` 或 `GuardianApprovalBroker` 获取明确裁决后方可执行。

#### Scenario: 复合 Shell 命令包含隐藏危险子命令

- **WHEN** 模型请求执行包含管道、子 Shell 或命令替换的复杂 Shell 字符串
- **THEN** `PilotNativeShell` SHALL 调用 `pilot-shell` Tree-sitter AST 拆解每一段实际执行的命令与重定向目标再送入权限判定
- **AND** 命中 `ask` 规则的调用 MUST 在收到用户批准或 Guardian 放行回执前保持挂起，拒绝时返回明确拒绝原因

### Requirement: 子代理 Worktree 隔离、蜂群协同、技能与 MCP 信任边界

写子代理 MUST 由 `SubagentService` 配合 `GitWorktrees` 在独立 Git Worktree 中执行并经 `MergeAgentWorktreeTool` 审校合回（非 Git 目录回退受限路径作用域）；跨代理协作 SHALL 支持 `/swarm` 消息板与 `/teamwork` 会话协同；技能发现 MUST 遵守 `PROJECT > USER > BUILTIN`（含 25 个内置技能）且不删除外部兼容目录；MCP 与 Ego Lite 浏览器接入 MUST 强制执行 `McpTrustStore` 与域名/CDP 护栏。

#### Scenario: 写子代理完成后安全合回与取消级联回收

- **WHEN** 写子代理在独立 Git Worktree 中修改代码并通过检查，或父运行被用户取消
- **THEN** 正常完成时 SHALL 通过显式合并工具将 diff 审校合回主工作区
- **AND** 父运行取消时 SHALL 级联终止子代理及其衍生命令进程并清理临时资源

#### Scenario: Ego Lite 单轮定向路由结束释放控制态

- **WHEN** 用户在单轮对话中触发 `/ego-browser` 或 `ego-browser` 技能执行浏览器任务并结束本轮
- **THEN** `EgoBrowserBackend` SHALL 仅在本轮定向路由至 Ego Lite 而不改写全局浏览器配置，并拦截 `Browser.close` / Cookie 清除等破坏性 CDP 调用
- **AND** 回合结束时 SHALL 调用 `releaseTurnControl` 将任务空间置为 `RELEASED` 以保留结果页且不锁死用户操作
