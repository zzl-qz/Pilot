# 结构重构决策记录

> 记录本轮结构重构中不可从代码直接看出的取舍。每条包含：背景、决定、后果。
> 与 [PLATFORM_REFACTOR_PLAN.md](docs-public/archive/PLATFORM_REFACTOR_PLAN.md) 第 13 节的批次表配合阅读。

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

**背景**：`Tool.execute` 返回中文自然语言，导致 30+ 处核心状态机用正则解析 `退出码:`、`状态:`、`可交互元素: 0` 等文案；`Message` 把 8 种内部角色塞进 `role="user"`。

**决定**：工具产出强类型密封 `ToolOutcome`，以不可变 `LedgerEntry` 追加至 `RunLedger`；由 `ModelView` 投影为保持 KV Cache 前缀稳定的精简模型消息，由 `ClientView` 投影为强类型 SSE 帧。

**后果**：彻底消灭自然语言 IPC，文案改写与多语言扩展不再破坏验证门、压缩器与审查器。

## ADR-104 程序员全流程引擎（`DevFlow`）与结构化验证适配器（`VerifyAdapter`）

**背景**：`GoalExecutionPolicy`（1,429 行）与 `VerificationCheck`（1,040 行）用词典猜命令行、把模型文本里的 `"->"` 当性能实证；`IndependentCodeReviewer` 异常时静默返回 `PASS`。

**决定**：引入自适应双轨 `DevFlow`（小改动直通快车道，复杂工程走「理解→设计→拆解→实施→增量验证→独立审查→Git/PR 交付」六阶段）；通过 `VerifyAdapter` 直接解析 Maven/Vitest/Jest/Pytest/Cargo/Go 机器测试报告；`ReviewGate` 实行 Fail-Closed（异常显式报失败态）。

**后果**：测试验证真实可审计、增量反馈更快、审查不再静默放水。

## ADR-105 单源契约、聚合快照、单一 SSE 与客户端薄壳化

**背景**：前端切换会话连发 10–12 次请求撞穿 HTTP/1.1 的 6 连接上限，3 套命令轮询并存，2 个浏览器 SSE 互抢，`store.ts` 与 `main.mjs` 分别膨胀至 1,240 行和 2,059 行，`main.tsx` 导入顺序倒置引发 1,685 处 `html[data-theme]` 权重内战。

**决定**：新增 `/api/workbench/snapshot` 与 `/api/sessions/{id}/snapshot` 聚合端点；统一非阻塞 SSE 通道；前端拆为纯领域切片与 CSS `@layer`；桌面端拆分职责模块并加固三平台（Windows ACL / macOS 窗口生命周期与模板托盘 / Linux 异步剪贴板与隔离 CDP）；非编码杂项隔离至可选插件边界。

**后果**：页面切换请求数从 10+ 降至 1 次，前后端与桌面端回归清晰可单测的薄层结构。
