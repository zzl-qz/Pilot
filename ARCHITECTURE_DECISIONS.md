# 架构与重构决策记录（ADR）

> **更新日期**：2026-12-15（`HEAD` `7b6b7ab2`）  
> 记录 Pilot 架构演进与结构重构中无法直接从代码一眼看出的关键取舍。每条包含：背景、决定、后果。  
> 配合阅读：[项目模块与技术导览](PROJECT_TECHNICAL_GUIDE.md)、[架构总览](docs-public/zh-CN/architecture.md)、[PLATFORM_REFACTOR_PLAN.md（历史归档）](docs-public/archive/PLATFORM_REFACTOR_PLAN.md)（本地工作区另含 gitignore 隔离的工程机制索引 `docs/README.md`）。

## ADR-1 包按「变化原因」划分，并用测试固定

**背景**：同一份知识写在多个包/类里，新增能力要改很多处。

**决定**：一个包只回答一个问题；每个含源码的包必须有 `package-info` 一句话职责；包级依赖必须无环；`session`、`tool` 的子包只能向下依赖。

**后果**：`PackageDependencyTest` 成为架构棘轮。新增包不写职责说明、把依赖缠回去都会直接失败。代价是移动文件时必须同步改章程，不能只在 IDE 里拖。

## ADR-2 执行循环只做决策，执行细节交给协作件

**背景**：`AgentLoop` 曾同时承担模型轮次、工具执行、上下文压缩、完成判定与收尾。

**决定**：按「变化原因」拆成协作件——`ToolTurn`（工具批怎么执行）、`RunFinisher`（这一轮怎么收尾）、`LoopUsageTracker`（用量怎么累计）、`DynamicPollTracker` / `RepeatState`（空转与重复怎么判）。`AgentLoop` 保留“是否继续/是否结束”的判断与共享状态。

**后果**：协作件只做单一职责，可以单独测试；工具结果记账、完成门、相位提示等共享状态仍留在循环里，通过回调传入。没有为了“看起来解耦”把这些状态也搬走，避免两个类重新互相依赖。

## ADR-3 工具批执行用回调而不是共享状态对象

**背景**：`ToolTurn` 需要写回工具消息、更新受影响路径、记录完成门、暂存图片。

**决定**：`ToolTurn` 只负责调度与并发控制，这些记账动作通过 `ToolTurn.Callbacks` 回传；不把 `CompletionGate`、`touchedPaths` 等循环状态塞进 `ToolTurn`。

**后果**：`ToolTurn` 可独立推理；回调用得较多，读代码时要顺着 `AgentLoop.toolTurn(...)` 看回调实现。这是有意的取舍：状态只有一个所有者。

## ADR-4 权限规则的文件 IO 与判定分离

**背景**：`PermissionRules` 同时读写用户/工作区配置与判断放行。

**决定**：`PermissionRuleStore` 负责读取、合并、保存、受信任工作区放行与指纹；`PermissionRules` 只保留规则模型、解析与 deny/ask/allow 判定。调用方直接依赖 store 做 IO。

**后果**：判定逻辑可以脱开文件系统测试；IO 的 POSIX 权限、原子写和并发锁集中在 store。匹配逻辑逐行未改，安全行为保持不变。

## ADR-5 工具自己声明读写了哪些路径

**背景**：上下文压缩按工具名硬编码参数键，工具执行时又解析一遍。

**决定**：`Tool` 增加 `readPaths` / `writtenPaths` 默认方法；文件与补丁工具实现；`ToolPaths` 统一路径校验与补丁头解析；`ToolCallPaths` 优先使用工具声明，工具没声明时回退到按名称解析；`ContextCompactor` 通过 `withToolLookup` 拿到工具实例。

**后果**：新增文件类工具只需实现两个方法就能被压缩器正确跟踪；动态工具（MCP、插件、浏览器）继续走回退路径，不会因为没声明而丢失行为。

## ADR-6 启动参数用显式记录，不再叠加重载

**背景**：`AgentRunService.launch` 有 5 层重载，布尔参数一路往下传。

**决定**：`LaunchOptions` 记录 + `begin` / `resume` / `continuation` / `regeneration` 工厂 + 链式设置；启动只有一个入口。

**后果**：调用点能看出“这是续跑还是重新生成”；新增启动模式不需要再加一层重载。`regenerate` 仍按原语义只在存在任务契约时置位。

## ADR-7 会话消息队列独立，锁与持久化同在队列内

**背景**：排队、引导、暂停状态散在运行服务里，同时被多个入口修改。

**决定**：`SessionQueue` 拥有内存缓存、持久化、版本校验、入队门控与暂停态；调用方拿到的 `inbox` 就是加锁对象。

**后果**：队列的并发语义只有一个实现；运行服务只保留“何时交接队列”的编排。代价是队列方法需要在同步块里调用，调用方仍要遵守这一约定。

## ADR-8 字符串契约按「变化来源」放置

**背景**：事件名、工具名、参数键、品牌名、版本号散落在 Java、TypeScript、安装脚本里；全部抽成常量会造成常量墙，继续裸写又会在跨层改名时漏改。

**决定**：按变化来源分四类处理——协议型（事件、工具名、结果前缀）用枚举或单一常量；部署型（端口、路径、密钥）走配置；版本/品牌型由构建产物注入；局部型（日志、异常、一次性 Map 键、SQL 文本）保留裸字符串。

**后果**：`EventType`、`ToolNames`、`ToolResults`、`PilotBrand` 各自成为唯一来源；`EventCodec` 的 switch、SQL 文本、前端字面量联合类型继续裸写，因为它们本身就是边界。工具参数键不抽字符串常量，而是走已有的 `BoundTool<T>` + `SchemaGen` + `ArgsBinder` 类型化路线；未迁移的 raw 工具保留局部键名，迁移时一并消除。
## ADR-9 哪些工具保留 raw Tool

**背景**：`BoundTool<T>` 要求参数是静态 record，Schema 由字段一次生成。部分工具的参数本身是动态的，或旧实现依赖严格类型校验。

**决定**：以下工具保留 raw `Tool`，不做 `BoundTool<T>` 迁移：
- `run_command`：参数 Schema 随是否启用命令任务变化；但仍引入独立的 `CommandArgs` 严格参数模型，集中解析布尔、工作目录、超时与脱沙箱语义，不套通用 `ArgsBinder`；
- 外部插件工具：Schema 由插件清单提供，不能在编译期声明。

其余工具均已迁移：`install_skill` 用 `@Param(strict = true)` 保留严格布尔；`coordinate_session`、`browser_agent` 使用静态 record；`spawn_agent` 通过 `parameterDescriptions()` 注入运行时“可用代理”说明。

**后果**：这些工具的键名只在自己的类内出现，不跨层复制；若要消除它们的字符串键，需要先扩展 `@Param`/`SchemaGen` 支持动态 Schema，或为严格校验提供显式绑定器，而不是简单套 record。

---

## ADR-101 双层实时代码图谱（`CodeIndex` + `CodeGraph`）替代正则全盘扫描

**背景**：`FileOutline` 用正则扫描 9 种语言且每次查询引用遍历最多 4,000 文件，注释和字符串被误判为引用；`LspManager` 未形成常驻语义索引且在 worktree 场景泄漏进程。

**决定**：建立双层代码图谱——快层基于文件哈希增量维护符号定义与导入边索引（支持按符号精准读取与变更影响半径分析），精层由带上限与生命周期回收的 `LspPool` 提供语义定义/引用与增量诊断。

**后果**：大幅降低盲读文件轮次与重构漏改风险；新增语言只需实现单个 ≤200 行的语法提取器。

## ADR-102 行指纹锚定补丁与跨文件原子事务（`AnchoredPatch` + `EditTransaction`）

**背景**：`old_string/new_string` 依赖抄写大量旧文本且对缩进与漂移敏感；多文件修改中途失败会留下脏盘；`RunSnapshotService` 依赖 `ThreadLocal` 导致后台共享工作区写子代理跳过快照。

**决定**：读文件时附带 2 位内容短哈希行锚点（如 `12:a4`），支持基于起止锚点与符号锚点的精准编辑；多文件变更统一通过显式 `EditTransaction`（零 `ThreadLocal`）在内存预演、校验增量诊断后再原子落盘并记录可一键回滚事务。

**后果**：编辑命中率提升、输出 Token 显著降低、彻底消除多文件半成品脏盘与后台线程漏快照。

## ADR-103 结构化事实账本与双通道投影（`RunLedger` + `ModelView` / `ClientView`）

**状态**：部分落地、双轨收口（`RunLedger` + `LedgerModelProjector` 已接入 `AgentLoop` 上下文压缩事实投影；未接入生产的 `com.pilot.core.pipeline` 中间件双轨抽象与 `ClientView` 投影已归档清理，工具执行与前端 SSE 帧统一沿现行 `ToolExecutor` 与 `com.pilot.core.event` / `SessionHistoryController` 主链路演进）。

**背景**：`Tool.execute` 返回中文自然语言，导致 30+ 处核心状态机用正则解析 `退出码:`、`状态:`、`可交互元素: 0` 等文案；`Message` 把 8 种内部角色塞进 `role="user"`。

**决定**：工具产出强类型密封 `ToolOutcome`，以不可变 `LedgerEntry` 追加至 `RunLedger`；由 `LedgerModelProjector` 投影为上下文压缩的精简事实摘要；不再另起 `ToolPipeline` / `ClientView` 平行栈，避免与 `ToolExecutor` 及规范事件流长期双轨背离。

**后果**：压缩交接保留结构化运行事实，同时消除零生产调用的中间层维护负担。

## ADR-104 程序员全流程引擎（`DevFlow`）与结构化验证适配器（`VerifyAdapter`）

**状态**：部分落地、双轨收口（`VerifyAdapter` / `VerifyCoordinator` / `VerificationFailureExtractor` 与 Fail-Closed 独立审查已落地生产；未接入生产的双轨 `DevFlowEngine` / `DevFlowState` / `DevStage` / `DevTrack` 已归档清理，研发流门禁统一收敛至现行生产主链路 `WorkflowGuard` + `IndependentVerificationGate`）。

**背景**：`GoalExecutionPolicy`（1,429 行）与 `VerificationCheck`（1,040 行）用词典猜命令行、把模型文本里的 `"->"` 当性能实证；`IndependentCodeReviewer` 异常时静默返回 `PASS`。

**决定**：通过 `VerifyAdapter`（`MavenSurefireAdapter` / `NodeTestAdapter` / `GenericCompilerAdapter`）与 `VerifyCoordinator` 解析机器测试与构建报告，并基于 `CodeGraph` 提供增量测试推荐；`IndependentCodeReviewer` 与 `AdversarialReasoningReviewer` 实行 Fail-Closed（异常显式报失败态）；研发阶段流转与计划审批统一由 `WorkflowGuard` 承载，不再保留平行的 `DevFlow` 状态机。

**后果**：测试验证真实可审计、增量反馈更快、审查不再静默放水，且研发流程状态机保持单一真源。

**后续更新（2026-12-16）**：为对齐 DSH 的模型自主验证，默认生产装配不再连线 `IndependentVerificationGate`；该组件保留为显式 opt-in 测试组件。验证命令由模型通过普通工具发起，运行时只记录真实结果，不再替模型执行隐藏的全仓测试或覆盖最终回答。

## ADR-105 单源契约、聚合快照、单一 SSE 与客户端薄壳化

**背景**：前端切换会话连发 10–12 次请求撞穿 HTTP/1.1 的 6 连接上限，3 套命令轮询并存，2 个浏览器 SSE 互抢，`store.ts` 与 `main.mjs` 分别膨胀至 1,240 行和 2,059 行，`main.tsx` 导入顺序倒置引发 1,685 处 `html[data-theme]` 权重内战。

**决定**：新增 `/api/workbench/snapshot` 与 `/api/sessions/{id}/snapshot` 聚合端点；统一非阻塞 SSE 通道（配标准 `event:heartbeat` 帧）；前端拆为领域切片 `src/store/*`、`src/api/*` 与按功能域拆分的 CSS；桌面端拆分职责模块并加固三平台（Windows ACL / macOS 窗口生命周期与模板托盘 / Linux 异步剪贴板与隔离 CDP）；非编码杂项隔离至可选插件边界。

**后果**：页面切换请求数从 10+ 降至 1 次，前后端与桌面端回归清晰可单测的薄层结构。

---

## ADR-106 Ego Lite 单轮定向路由、控制态释放与双端安全护栏

**背景**：用户经常需要在浏览器任务中复用本机已登录站点并与浏览器人工协作，但又不希望为了单次任务修改全局内置 Playwright 引擎设置，也不希望 Agent 结束本轮后继续锁死 Ego Lite 任务空间或通过 CDP 清空整档 Cookie/缓存。

**决定**：
1. 在 `EgoBrowserBackend` 中通过跨平台可执行探测与 `ego-browser nodejs` + `ego-bridge-template.mjs`（stdin 传递 JSON，零 Shell 注入）接入 Ego Lite；
2. 在 `BrowserBackend` 新增默认方法 `releaseTurnControl(sessionId)`，单轮 `browser_agent` 结束及 `BrowserRuntime.releaseSessionControls` 时退出控制占用并保留结果页（`SpacePhase.RELEASED`），区分于人工接管的 `HANDED_OFF`；
3. `BrowserMode.parse(input, requestedSkill)` 识别 `/ego-browser` 与显式 `ego-browser` 技能并置位 `preferEgo`，`AgentRunPreparation` 将本轮 `browser_agent` 定向路由至 `BrowserRuntime.forEgoSession()` 视图而不改写全局设置；`BrowserSubagentTool` 通过 `BrowserRuntime.unwrap` 解包底层运行时同步子泳道标签；
4. `EgoBrowserBackend` 强制复用与内置 sidecar 一致的 `PILOT_BROWSER_DENY_HOSTS` / `ALLOW_HOSTS` 策略，并硬拦截 `Browser.close` / `Network.clearBrowserCookies` / `Network.clearBrowserCache` 与 CDP `sessionId` 伪造。

**后果**：零依赖默认关闭，按需单轮即可切入本机 Ego Lite 复用登录态，结束不锁空间且保留完整 Pilot 审批与证据链；代价是 `BrowserRuntime` 需维护会话视图包装与底层解包契约（详见 [浏览器自动化与 Ego Lite 指南](docs-public/zh-CN/browser-automation.md) 及本地机制文档 `docs/mechanisms/18-browser-automation-observation.md`）。

## ADR-107 三级技能发现、外部兼容目录保护与 `/<name>` 渐进回落

**背景**：开发者本机往往已经在 `~/.agents/skills`、`~/.claude/skills`、`~/.cursor/skills` 等目录维护了既有技能库，且很多外部生态技能未在 frontmatter 中声明 Pilot 专有的 `command` 字段，无法直接从输入框 `/` 菜单唤起。

**决定**：
1. 确立 `PROJECT > USER > BUILTIN` 三级扫描与同名静默遮蔽，在 `pilot-core` 内置 25 个常用工程技能（含 `ego-browser`、`swarm`、`plan-interview`、`deep-boost` 等），默认按需发现以保护上下文预算；
2. 通过 `pilot.skills.discover-user-compat`（默认 `true`，单测环境关闭以隔离宿主机）自动发现 `~/.agents/skills`、`~/.agent/skills`、`~/.claude/skills`、`~/.cursor/skills`，保持 Pilot 自有目录优先，且 Pilot 卸载流程**绝不删除外部兼容目录文件**；
3. 前端 `resolveSkillSlashName` 支持未声明 `command` 的外部技能回落为 `/<name>` 进入斜杠命令菜单，同时避让内置保留系统指令集合且显式声明优先。

**后果**：用户无需迁移或重写既有技能即可在 Pilot 中复用，上下文消耗保持受控，外部目录零误删风险（详见 [技能与项目规则指南](docs-public/zh-CN/skills-and-rules.md) 及本地机制文档 `docs/mechanisms/14-project-rules-skills.md`）。

## ADR-108 提示词 KV Cache 前缀稳定化与动静分层装配

**背景**：实测 `pilot.db` 1,200 次模型请求发现，稳态 `append_only` 缓存命中率已达 95.9%，但未命中 token 主要来自压缩改写中段、跨 run 冷启动与会话中途激活延迟工具引发的 `tools_changed`（本地实测记录见 `docs/PROMPT_CACHE_RESEARCH.md`）。

**决定**：
1. 系统提示词首轮冻结，工作区情景记忆召回与当轮动态任务状态挂接在当轮输入后缀而非改写首条 system；
2. `ToolRegistry` / `DeferredToolRegistry` 对延迟工具严格执行末尾追加，并对高概率工具（如附件存在时的 `read_attachment`）在首轮预激活；
3. 压缩请求的 `prefix` 复用路径维持 `toolsDisabled=true` 的安全契约（禁止摘要调用擅自触发工具，不以安全换缓存），同时通过 `ContextCompactor.prefixDecision(...)` 输出 6 类明确否决原因用于可观测排障。

**后果**：兼顾高稳态缓存命中率与工具调用安全边界，后续缓存优化建立在可复现的 `prefix.change` 与 `prefixDecision` 指标之上。

## ADR-109 子代理 Git Worktree 写隔离、蜂群消息板与跨会话协同

**背景**：早期的内存 `DiffSandbox` / `MultiAgentService` 方案无法为写子代理提供完整可读写的独立文件树（新文件无法复读、命令仍在主工作区运行、重启后内存提案丢失）。

**决定**：将多智能体收敛为统一 `SubagentService` 体系——只读探索裁剪父级只读工具集，写子代理通过 `SubagentCheckouts` / `GitWorktrees` 在独立 Git Worktree 中运行并经 `MergeAgentWorktreeTool` 审校合回；引入 `SwarmBoardService`（`/swarm`）支撑多代理共享消息板协作，引入 `SessionCoordinationService`（`/teamwork`）提供跨会话在线状态、文件认领与交接。

**后果**：写子代理拥有真实独立文件系统与完整构建/测试能力，取消可级联回收子代理及其命令任务；代价是依赖 Git 仓库环境，非 Git 工作区需回退至受限 `AgentScope` 路径约束（本地机制文档见 `docs/mechanisms/07-multi-agent-dispatch.md`）。
