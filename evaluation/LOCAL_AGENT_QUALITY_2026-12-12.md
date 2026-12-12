# Pilot 本地任务可靠性复核

基线为 `5ad7802a`，复核日期为 2026 年 12 月 12 日。范围包括本地工作区、浏览器、Web、桌面、命令执行与模型协议。所有案例都可以使用临时目录、脚本化模型或本地服务验证，无需上传项目或开通新服务。

[104 个检查点逐项核查](LOCAL_AGENT_CHECKLIST_2026-12-12.md)按场景列出了已验证的条件、只覆盖部分情况的行为和仍缺对照的实验。产品参照只采用能在本地复查的工作流。每组测试只用于说明对应行为。

## 用户最容易遇到的三个问题

| 用户交给 Pilot 的事 | 原来容易出错的地方 | 现在怎样验收 |
|---|---|---|
| 只把 `calc.js` 中的减法改成加法 | 一处改动也要列计划等待审批。没有工程配置时可能不断要求补测试 | 交互式 AUTO 模式确认是用户点名的已有文件和低风险局部修改后，先读原文，再精确编辑。真实服务端测试用三次脚本化模型回复做完修改并运行 Node 检查。没有测试入口时，简单脚本可仅报告语法检查，明确标出运行行为未验证。要求实测或使用 Goal 时不走这个回退 |
| 前后端一起改，创建 PR 遇到 503 后保留输入 | 后端单测可能让整个任务收尾。点击完成也可能被当作业务成功 | 独立核对各项目的检查。浏览器区分动作、请求与动作后的页面状态。预检失败保留草稿，重试只重做预检。写请求仍由用户发起。接口故障通过本地替身复现 |
| 修到一半改要求，再接着上次干 | 压缩后遗失限制。旧任务迟到的通过结果、另一个目录的同名命令可能被采信 | 保留原始请求、后续纠偏、禁止项、尚未解决的失败和任务引用。重跑要核对命令与工作目录。旧版本的后台结果只供追溯。子代理取消或跨父运行重复查询不能重新提供通过依据 |

审核时可先看 [服务端工作流测试](../pilot-server/src/test/java/com/pilot/server/agent/ServerCodingWorkflowIntegrationTest.java)、[混合项目验证测试](../pilot-core/src/test/java/com/pilot/core/loop/CodingWorkflowEndToEndTest.java)、[浏览器集成测试](../pilot-core/src/test/java/com/pilot/core/browser/BrowserIntegrationTest.java) 和 [Git 交互测试](../pilot-web/frontend/scripts/git-changes-smoke.mjs)。

## 两个从用户入口发现的问题

**浏览器里的保存是否成功。** 主代理实际上把交互委派给 `browser_agent`。旧测试可以直接给 Goal 传入点击和页面观察，但走主代理入口时只留下子代理总结。现在由本地浏览器提供动作记录，并按调用、标签页、任务要求和源码版本核对。测试让子代理在每种情况下都声称保存成功，只有同一标签页在点击后出现指定文字才能通过。缺少标签编号、其他标签页展示成功、原页面还在加载或只有口头总结时均不通过。可查[主代理入口用例](../pilot-server/src/test/java/com/pilot/server/agent/AgentRunPreparationTest.java)。

**重启后立即点继续。** 一次实测中，工作台已经可访问，恢复报告仍显示扫描未完成。新任务的租约被旧任务扫描释放。现在服务先处理旧运行和任务状态，再接收请求，同时排除本实例正在运行的检查点。[双会话恢复测试](harness/recovery-smoke.mjs)通过本机临时工作台分别批准两份计划，强制停止自建进程后检查会话能否分别继续，计划是否重复弹出，文件是否只创建一次，消息能否从断点按序补发。

## 与同类工具怎么比较

[Codex 的本地执行循环](https://openai.com/index/unrolling-the-codex-agent-loop/)介绍了指令、工具结果与自动上下文压缩的衔接。Pilot 对接多种模型，先把用户原话、未决事项、证据出处和失败恢复入口保存在本地可核对的状态里。不同端点的原生压缩对任务成功率的影响仍需同题对照。

[Antigravity Boost](https://antigravity.google/docs/boost/) 和 [Teamwork](https://antigravity.google/docs/teamwork/) 将困难问题的反例验证与多任务协调分开。Pilot 在本地使用独立上下文、受权限约束的工具、工作树预览和统一预算。简单任务减少打断，复杂排障可以提出反例并核对真实执行结果。复核者的文字意见无法单独证明实验成功。

这些文档提供可观察的产品行为参照。本轮没有使用相同模型、权限、成本和隐藏验收题对三款产品做盲测，不能从下面的回归测试推算产品排名。

## 13 组检查要点

| 范围 | 具体回归条件 | 可复查的用例或入口 |
|---|---|---|
| A 测试确实执行 | 跳过、仅收集、仅编译、全跳过、零用例与报告中有失败均不能当作测试通过。旧的全绿 XML 不能覆盖本次失败。TAP 与 JSON 混合时保留失败 | `VerificationCheckTest`、`VerifyCoordinatorTest`、`CommandTaskManagerTest` |
| B 复用范围 | `URLTest` 与 `UrlTest` 分开。Maven 静默开关不改变同一目标。保留目录、模块和长命令中间部分的差异。启动后又改码的后台进程不能验证新版本 | `AgentLoopTest`、`RunCommandToolTest`、`CompletionGateTest` |
| C 项目选择 | 按目录和生态去重。同目录 Node 与 Go、Maven、Gradle、Python 或 Rust 分别验证。互不依赖的失败一次汇报，同轮只消耗一次修复机会。自定义验证入口优先 | `CodingWorkflowEndToEndTest`、`VerificationPolicyServiceTest` |
| D 跟随要求 | 区分只读、澄清、精确小改和需计划审批的任务。询问进度不重置范围。必需项、可选项分别记录。文档也受显式路径策略约束 | `WorkflowGuardTest`、`GoalExecutionPolicyTest`、`RunValidationRecorderTest` |
| E 纠错力度 | 缺工具、依赖不可用、权限受限、空测试先核对环境与入口，不扣断言修复预算。重复失败有上限。过期、未运行、报告失败分开呈现 | `CodingWorkflowEndToEndTest`、`validation-strip.test.mjs` |
| F 根因证据 | 已有 H1 时自动编号使用 H2。并发更新不冲突。结论须引用当前观察。改判需要新轮次及理由 | `RecordHypothesisToolTest`、`SchemaContractRoundTripTest` |
| G 独立复核 | 针对有争议的行为提出可检验反例。核对真实执行者、目标和结果。取消、预算不足、缺少证据时明确说明 | `AdversarialReasoningReviewerTest`、`Wave1AgentLoopUpgradeTest` |
| H 浏览器 | 将点击与保存结果分开。按标签页、动作、请求方法和后续观察核对。接管后失效的引用须重取。普通等待不能证明已出现指定成功提示 | `BrowserIntegrationTest`、`BrowserSubagentToolTest`、`AgentRunPreparationTest`、`GoalExecutionPolicyTest` |
| I 定位与编辑 | 从中文文案查翻译键、实现和测试，保留栈路径与行号。局部已读不授权未读内容。写入前和回滚时复查并发保存 | `PreFlightLocatorTest`、`EditFileToolTest`、`ApplyPatchToolTest` |
| J 压缩与恢复 | 检查连续压缩、同名命令、未结束任务、长限制中间的禁止项和溢出提示。长期记忆区分临时故障与已证实修复，过滤敏感值。重启后新运行的租约保留 | `ContextPinsTest`、`ContextCompactorTest`、`PersistentMemoryAndSkillSynthesisTest`、`RunStateTrackerTest` |
| K 子代理与合入 | 核对父运行、取消、预览版本、目标分支和授权文件。工作树的检查不可代替合入后的验证。分片和复核共用预算，保留父任务收尾余量 | `GitWorktreesTest`、`SubagentApprovalAndConsoleTest`、`AgentRunServiceTest` |
| L 模型协议 | 合并并行工具调用，拒绝残缺或冲突参数，避免重复执行。能定位时仅降级出错图片。重放的用量事件不重复计费 | `ProviderReplayFixtureTest`、`TextToolCallProtocolTest`、`ToolImageLoopTest`、`request-usage.test.mjs` |
| M 外部验收 | 分开统计正常结束、外部通过、明确误拦和缺少验收结果。重复试次单列。缺少费用信息时保留未知 | [评测脚本和复现说明](harness/README.md) |

## 证据边界

- 只对测到的日志写入热点做性能调整。25 MiB 输出、10 MiB 磁盘上限的压力用例在基线等待 45.22 秒后仍是运行中。调整滚动缓冲与 UTF-8 字节计数后，同一台机器两次完整构建中的用例耗时分别为 4.44 秒和 5.65 秒，均满足磁盘上限。这个结果不代表整体任务时延。
- macOS arm64 使用 JDK 25、Node 22、本地 Chromium 与 Electron。Windows 命令、路径分隔符、换行和部分 Unix 分支用模拟输入覆盖。真实模型调用、其他操作系统宿主和所有语言工具链仍需分开实测。
- 项目声明的自定义脚本可能只提供退出码。无可用例数时报告证据边界。文件读写保护按已读行和版本判断，无法代替文件系统对所有外部写入的原子锁。旧客户端没有提交预览版本时，合入保护只能覆盖服务端取得预览之后的变化。
- [历史归档](multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/per-task-matrix.json)中，旧候选 `9b862d35` 外部通过 24/40，正常收尾且通过 23/40，37 次正常结束中有 14 次外部验收失败。该数据用于检查统计口径。当前版本的收益需要固定题目、模型、预算和环境，交错重复运行后再计算。
- 共享协议的跨语言消费端识别、模型路由与工具集取舍、复核误拦率、不同压缩方式下的长期成功率仍缺同条件实测。当前实现保留现有模型选择和本地权限边界。
