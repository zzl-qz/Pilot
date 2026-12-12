# Pilot 本地任务逐项核查

本表配合[本地任务复核报告](LOCAL_AGENT_QUALITY_2026-12-12.md)使用，基线为 `5ad7802a`。每组八项，覆盖用户操作、回归条件和仍需做的实验。优先看 C、D、H、J 四组，分别对应漏测、验收与要求不符、点击后误报成功和中断后重复操作。

104 个检查点中，19 项有直接验证，75 项覆盖了部分条件，10 项缺少直接证据。“已验证”只指表中列出的场景。部分检查点描述拟议的实验，若没有同条件的模型、平台或人工标注数据，保留相应限制。这些数字不能换算成产品完成率。

## 优先补测的场景

- 同样一批检查结果，分别经普通会话、Goal、验证记录和最终凭证核对，查看结论是否一致。对应 B8。
- 将同一个失败用例在原始提交和候选提交上各跑一次，区分已有故障和本次引入的故障。对应 E3。
- 比较相同预算下的独立复核，分别记录误拦、漏判和额外调用费用。保留题需与开发调试题分开。对应 G8、M3。

下表的 Java 用例可按类名或方法名在 `pilot-core/src/test`、`pilot-server/src/test` 中定位。浏览器脚本与评测入口见[评测说明](harness/README.md)。

## A 确认测试实际执行

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| A1 | 在 Maven 参数解析中区分生命周期与跳过开关。解析布尔值，保留编译结果 | 部分覆盖 | `distinguishesExecutingTestsFromEnumeratingCompilingOrSkippingThem` 区分 Maven 跳过开关和显式 false。跳过测试的 verify 归为 OTHER，未保留构建结论。 |
| A2 | 区分枚举、收集与运行。识别目标测试运行器收到的参数 | 已验证 | `distinguishesExecutingTestsFromEnumeratingCompilingOrSkippingThem` 排除 Jest、Playwright 列举和 pytest 收集，保留定向执行。覆盖命令解析。 |
| A3 | 区分构建测试二进制与执行断言。对包装脚本保留实际结果核对 | 已验证 | `VerificationCheckTest` 排除 Go 列举和 Cargo 只编译。`packageScriptNameDoesNotTurnAnEchoOrDiscoveryIntoPassingTests` 验证 npm 脚本内容，覆盖占位和列举脚本。 |
| A4 | 将命令意图、进程状态、测试结果分别记录。执行者已有检查与独立门禁共享同一判断 | 已验证 | `commandEvidenceRejectsContradictorySuccessfulTestOutput` 和 `zeroExitCannotOverrideEmptySkippedOrFailingReports` 均拒绝退出码为零的失败报告。两条路径共用 `VerifyCoordinator.testCheck`。 |
| A5 | 测试结果分为确实执行、无匹配、全跳过、失败、输出不可判定。失败数优先于零退出码 | 部分覆盖 | `zeroCasesAreNotFailedAssertionsAndMixedFormatsCannotHideFailure` 区分零执行、部分执行和失败。尚未逐例核对指定必测项是否被跳过。 |
| A6 | Maven 解析前记录本次运行的报告集合和摘要。只接纳本次新写且归属所选模块的报告 | 已验证 | `managedTestUsesOnlyReportsWrittenForTheSelectedModule` 覆盖所选模块的新报告、旧报告及别处写入。Surefire 以时间和 SHA-256 比较，未实测并发写同一报告。 |
| A7 | 对 TAP 和 JSON 的多段汇总分别解析，避免只取首组或重复累计父子摘要 | 部分覆盖 | `skippedOnlyRunsAndLaterFailingSummariesAreNotPassingTests` 拦截后段 TAP 失败。JSON 和 TAP 仍按匹配项累加，父子汇总去重未验证。 |
| A8 | 对没有结构化报告的命令保留可信命令结果，标清证据强度。自定义脚本可由项目声明有效验证方式 | 部分覆盖 | `noOpScriptsCannotProveTestsAndSilentCustomChecksDiscloseTheirLimits` 验证自定义静默命令会说明用例数未知。普通会话账本未单独标注证据强度。 |

## B 核对重试的目标

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| B1 | 在命令被截为 240 个字符前提取运行器、工作目录、模块、选择器和环境摘要。显示用字符串与判定用数据分开 | 部分覆盖 | `commandEvidenceDistinguishesWorkdirAndHiddenTestSelectors` 验证长命令截断后保留可区分的摘要。环境摘要和脱敏后的跨层比较未验证。 |
| B2 | 仅对已知不区分大小写的可执行名或参数名做归一化。保留类名、方法名和模式串的大小写 | 已验证 | `aRetryMustCoverTheSameCaseSensitiveTargetAndModule` 证明 URLTest 和 UrlTest、大小写不同的 pytest 路径不能互相消除失败。覆盖字符串判定。 |
| B3 | 以运行器为单位忽略经证实只影响输出的参数。测试过滤、执行配置和模块参数仍参与判定 | 已验证 | `sameTestSelectionRerunWithEquivalentSwitchesRecoversPriorFailureButAnotherSubsetDoesNot` 验证 Maven 静默参数不影响同一用例重试。换模块、选择器或配置仍保留失败。 |
| B4 | 标识同名脚本的真实执行目录。相对路径按本次工作区解析，路径分隔符独立处理 | 部分覆盖 | `differentCommandsAndWorkdirsCannotHideFailedCheckButSameCheckCanRecover` 区分同名脚本的目录。中文和空格路径有用例，Windows 跨盘符待实测。 |
| B5 | 对组合命令保留每段结果。没有单段证据时只给组合结果，无法证明执行的后续段标未知 | 部分覆盖 | `chainOperatorsKeepTheirMeaningAndNativeExitCode` 验证失败短路及整条命令退出码。尚无逐段证据区分测试成功后打包失败。 |
| B6 | 异步任务以任务 ID 关联启动、轮询与完成。用启动版本和结束版本判定期间是否有相关改动 | 部分覆盖 | `backgroundTestsStartedBeforeEditingCannotValidateTheEditedCode` 验证任务启动后改码会使旧结果失效。重复轮询完成任务只入账一次尚未核实。 |
| B7 | 对范围的包含关系只接受可证明的情况。存疑时再跑原失败用例 | 部分覆盖 | `passingIdenticallyNamedTestInAnotherModuleCannotClearFailure` 保留其他模块的原失败。全量报告对原失败用例的包含关系、分片和标签组合待验证。 |
| B8 | 将同一批录制事件喂给核心门禁、普通会话、Goal、验证账本和最终凭证 | 待验证 | `goalKeepsThePassingCheckButDoesNotVerifyAMissingPolicyRequirement` 只核对 Goal 和账本。未找到同一批事件贯穿核心门禁、普通会话、Goal、账本和凭证的回放结果。 |

## C 多项目检查范围

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| C1 | 探测阶段先保留所有命中的模块和各自的文件，再归并为可执行的检查列表。保留原单项目入口以兼容现有调用 | 已验证 | `scopedChecksCoverEveryChangedProjectAndOnlyReuseMatchingEvidence` 核对 Maven 和 Node 的检查范围。用两种文件顺序模拟 Windows 与 Unix 的命令选择，均得到两个独立入口。 |
| C2 | 遍历不同清单所在目录，不依赖恰好只有一个子项目。单独区分根集中脚本与独立子包 | 已验证 | `scopedChecksCoverEveryChangedProjectAndOnlyReuseMatchingEvidence` 覆盖两个独立 Node 包。`rootCodeDoesNotBorrowUnrelatedSubprojectAndSharedDirectoryChecksBothEcosystems` 防止根源码借用无关子项目。 |
| C3 | 复用证据前按目标集合做差。将已有 `hasPassingTestForCurrentVersion` 布尔结果限于它能证明的范围 | 已验证 | `scopedChecksCoverEveryChangedProjectAndOnlyReuseMatchingEvidence` 用模拟运行器验证后端通过只补前端，两个目标均通过时不追加执行。 |
| C4 | 构建前端资源和运行前端断言分别记账。顶层脚本能提供子项目报告时，接受其覆盖的部分 | 部分覆盖 | `unknownScriptCannotReplaceUnitTestsAndDocsDoNotSelectSiblingProjects` 区分静态检查和单测。顶层聚合脚本如何按子报告分配两端覆盖仍待验证。 |
| C5 | 项目配置声明的必需检查优先，自动探测只补齐未明确覆盖的目标。为全局自定义命令保留项目原有合同 | 部分覆盖 | `missingRequiredCheckIsVisibleBeforeDeliveryAndPolicyCannotExecuteShellText` 和 `invalidPolicyFailsClosed` 覆盖缺项和损坏策略。自动探测仍先于策略核对，未按策略预先消除重复检查。 |
| C6 | 共享协议、公共 DTO、导出类型变化时，用依赖图和真实引用确定直接消费端。先把候选测试记入观察记录 | 部分覆盖 | `parsesWindowsCompilerPathsAndPlansIncrementalTests` 验证依赖图可给出候选测试。未找到生产流程调用 `planIncrementalTests`，共享字段变化未证明会触发消费模块验证。 |
| C7 | 删除与重命名同时考虑旧路径和新路径。构建清单、锁文件、测试配置按项目范围扩展 | 部分覆盖 | `renamesAndEditsInOneStep` 记录新旧路径，`documentationOnlyChangeDoesNotRequireBuild` 排除纯文档。跨包移动和锁文件变动触发哪些套件待验证。 |
| C8 | 单个目标失败后照常收集不依赖它的诊断，保留原权限、取消与总预算。汇总每项的成功、失败、缺失、受阻 | 已验证 | `collectIndependentFailuresInOneRepairRoundAndStopOnCancellation` 覆盖模拟三包独立失败、只重试失败项及取消停止。`automaticReverificationStillRespectsPermissionMode` 覆盖权限约束。 |

## D 按用户要求验收

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| D1 | 从原话区分必须满足的行为、禁止改动、可选偏好。为多要求保留短原文和稳定编号 | 部分覆盖 | `explicitChecklistRetainsIndividualRequiredAndOptionalObservations` 区分用户分行列出的必选和可选条件。句内并列、禁改条件和跨纠偏稳定编号未覆盖。 |
| D2 | 在已有计划的 verification 字段写明操作和可观察结果。纯问答、微小变更不新增仪式 | 部分覆盖 | `scenario2CodingEnforcesClassifyPlanApprovalPersistAutoTestAndAutoFixLoop` 拒绝缺验证方式的计划。`WorkflowGuardTest` 覆盖问答和小改。尚不判断“测试一下”是否足够具体。 |
| D3 | 验收条件按证据类型匹配。读代码支持静态事实，命令输出支持实际运行，截图与交互记录支持可见行为 | 部分覆盖 | `explicitlyRunningTestsNeedsARunAndNotJustCommandSource` 区分阅读和实际运行。`browserSubagentSuppliesOnlyHostObservationsToGoal` 从主代理工具入口核对委派后的实际点击和页面观察。任意静态条件与文件事实的对应关系仍待验证。 |
| D4 | 对 Goal 的引用校验追加内容相关性。保留已有成功、时效、必填检查，再核对具体对象和观察值 | 部分覆盖 | `browserSubagentSuppliesOnlyHostObservationsToGoal` 验证同一次委派的点击与状态文案。跨标签页、标签未知、只有文字报告和错误文案均不能通过。未逐项核实操作对象或同份报告中的多条断言。 |
| D5 | 用户中途改变要求时只撤销冲突条件，回看仍标完成的旧步骤。更新目标后的首个写动作重新检查范围 | 部分覆盖 | `correctionDuringModelRequestSkipsObsoleteToolBatch` 阻止执行旧指令，`correctionInvalidatesOldVerificationButRetainsChangedFileFacts` 保留改动事实。只撤销冲突条件尚未验证。 |
| D6 | 普通任务对明确的多目标和跨模块缺口主动补查。只有需要持续跟踪或等待才考虑升级 Goal | 部分覆盖 | `ordinaryTaskFinishesWithoutAnyReviewerCall` 证明普通任务不增加审查轮，`scopedChecksCoverEveryChangedProjectAndOnlyReuseMatchingEvidence` 验证跨项目补查。桌面与移动端行为缺口未逐项核验。 |
| D7 | 凭证区分命令成功、检查范围、用户行为和人工验收。证据过期沿用现有状态，不再平行维护另一套标记 | 部分覆盖 | `includesRecordedBrowserEvidenceInBundleAndMarkdown` 保留浏览器证据，`staleEvidenceRevokesAcceptanceButKeepsWhatTheUserWrote` 验证过期撤销。三端显示一致性待实测。 |
| D8 | 区分有解缺口、等待中、需外部输入和已知无法完成。理由绑定一个可执行的下一步 | 部分覆盖 | `repeatedResearchFailureDisablesOnlyThatRouteAndStillAllowsDelivery` 和 `scheduledWaitStopsRequestsAndRemainingToolCalls` 覆盖失败路线与预约等待。真实浏览器不可用时的替代检查和停止重试仍待验证。 |

## E 失败后的处理

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| E1 | 先确定程序有没有启动、测试有没有执行，再决定是否修改源码。错误日志和退出状态结合判断 | 已验证 | `CodingWorkflowEndToEndTest.repairBudgetDistinguishesFailedAssertionsFromUnavailableTools` 与 `missingRunnerIsAnEnvironmentProblemRatherThanAnAssertionFailure` 模拟同为退出码 127 的断言失败与命令缺失，只有前者扣修复次数。 |
| E2 | 分开权限、超时、依赖缺失、配置错误、编译错误、断言失败和无用例。接入已有错误分类 | 部分覆盖 | `CodingWorkflowEndToEndTest.repairBudgetDistinguishesFailedAssertionsFromUnavailableTools` 覆盖权限、依赖和网络故障，`zeroExitCannotOverrideEmptySkippedOrFailingReports` 覆盖空跑，超时、配置和离线恢复尚未逐类验证。 |
| E3 | 复现前区分原有失败与本次引入的失败。能安全取得同一基线时才做对照 | 待验证 | `CompletionGateTest.baselineFailureWithoutCodeEditStillHaltsAsVerificationFailed` 只验证未改代码时保留失败，尚无同环境重跑基线并分开报告旧失败和新增失败的证据。 |
| E4 | 为同一失败保存精确签名及归类线索。行号、随机目录等仅在确定无业务含义时归一化 | 部分覆盖 | `VerificationFailureExtractorTest.extractsCompilerAndTypeScriptDiagnosticsWithStableSignature` 验证编译诊断签名稳定，尚未验证行号漂移可合并且业务期望值变化可区分。 |
| E5 | 对重复失败先比较新证据。首次失败提炼关键断言，继续失败时更换复现方式、调用路径或交给复核者 | 部分覆盖 | `PhaseRoutingModelClientTest.routesPlanningToExecutionAndEscalatesBackToPlannerWhenStuckOrFailing` 验证失败回到规划，熔断前能否实际切换验证路径仍待实测。 |
| E6 | 分离首次执行、已用修复次数、连续同因失败和全局预算。确定哪种成功允许重置局部计数 | 部分覆盖 | `CodingWorkflowEndToEndTest.collectIndependentFailuresInOneRepairRoundAndStopOnCancellation` 验证多项失败合计一轮、成功项不重跑和取消，单项修复后另一项新失败的累计上限尚待验证。 |
| E7 | 结合工具输入、归一化观察和目标版本检测 A→B→A→B 空转。保留对异步任务进展的例外 | 部分覆盖 | `AgentLoopTest.stopsAfterFourRoundsThatOnlyRepeatUnchangedObservations` 与 `allowsBoundedRepeatedPollingWhileBackgroundCommandIsRunning` 验证重复观察停止及后台轮询例外，交替改写的等价操作尚未验证。 |
| E8 | 修复后先跑原失败用例，再跑最接近的相邻边界。失败用例消失、改名、被禁用都需说明 | 部分覆盖 | `GoalExecutionPolicyTest.sameTestSelectionRerunWithEquivalentSwitchesRecoversPriorFailureButAnotherSubsetDoesNot` 验证换子集不能抵消原失败，测试改名、断言变化和邻近边界补测未闭环。 |

## F 核实根因

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| F1 | 自动编号使用原子占位，跳过所有已存在的编号。显式更新指定编号继续可用 | 已验证 | `RecordHypothesisToolTest.automaticIdsSkipOccupiedNumbersEvenUnderConcurrentAllocation` 预占 H1、H3 后自动分配 H2，再并发分配 50 次，编号唯一且旧记录保留。 |
| F2 | 区分创建与更新。省略的字段在更新时保留。非法状态给出明确反馈，已确认结论变化要能追踪 | 已验证 | `RecordHypothesisToolTest.statusOnlyUpdatesPreserveOriginalCriteriaEvidenceAndRound`、`invalidInputsAndLateRoundsDoNotEmitOrOverwrite` 与 `changesToClosedHypothesesNeedANewRoundAndReasonAndKeepTheirSource` 覆盖局部更新、乱序拒绝及带理由重开。 |
| F3 | 确认或否定假设时核验引用。输入文字解释可以保留，同时核对事件 ID、版本和原始观察 | 已验证 | `RecordHypothesisToolTest.guessesAndInventedReferencesCannotBecomeVerdicts` 与 `boostUsesOnlyLinesDeliveredByTheCurrentRun` 验证只接受本轮实际返回且能定位的工具证据，引用有效性不证明因果。 |
| F4 | 只为存在歧义的排障或显式 boost 建立竞争解释。每个解释给出会推翻它的现象 | 部分覆盖 | `AgentRunPreparationTest.planModeStripsAllWriteToolsAndMarksReadOnlySession` 检查普通与增强模式的提示差异，真实模型对简单问题和多解问题的选择尚未实测。 |
| F5 | 下一步优先选择能区分多个原因的最小实验 | 待验证 | `AdversarialReasoningReviewerTest.hypothesisAssertionsAreNotIndependentObservations` 使用已有点击和请求记录，尚无自主选择一次点击并串联回调、逻辑请求标识及网络请求的实验。 |
| F6 | 找得到原行为时，先锁定能失败的例子。对偶发错误保存随机种子、时间条件或可控调度 | 待验证 | `CodingWorkflowEndToEndTest.scenario2CodingEnforcesClassifyPlanApprovalPersistAutoTestAndAutoFixLoop` 仅覆盖模拟修复循环，尚无固定时序或种子重放双击故障的修前、修后证据。 |
| F7 | 将用户纠偏和新的反例传回现有任务记录。对结论关联的代码和环境做版本检查 | 部分覆盖 | `RecordHypothesisToolTest.changedFilesCannotSupplyStaleCitationsAndCorrectionAllowsARealReread` 覆盖文件变更及纠正后重读，环境变化及原探针覆盖范围是否仍有效尚未验证。 |
| F8 | 让报告区分现象、推断、直接证据与未排除项。重大结论能追到对应输出 | 部分覆盖 | `AdversarialReasoningReviewerTest.hypothesisAssertionsAreNotIndependentObservations` 区分假设与独立观察，`agent-events.test.mjs` 验证来源展示，最终答复能否区分推断、反证和未知原因尚待实测。 |

## G 独立复核

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| G1 | 保留现有文本质疑作为第一步。只在跨模块协议、数据迁移、并发、反复失败或缺关键证据时加独立复现 | 部分覆盖 | `AdversarialReasoningReviewerTest.simpleCopyOrUnrelatedRequirementsDoNotLaunchAnExperiment` 与 `boostAsksForAScopedExperimentAndAcceptsOnlyActualVerifierChecks` 覆盖简单任务跳过及高风险定向复核，实际缺陷检出率未知。 |
| G2 | 复核者先看用户原话、基线、候选差异与允许的工具，再独立给出最可能坏掉的行为 | 部分覆盖 | `AdversarialReasoningReviewerTest.boostGivesTheReviewerAScrubbedBaselineAndRecentCounterevidenceBeforeTheClaim` 检查脱敏基线和反证先于作者结论，未对照实测作者语气对复核结果的影响。 |
| G3 | 先用现有 reviewer 做静态检查、verifier 做定向命令。确需写反例时用隔离工作区的 worker，限制在测试文件 | 部分覆盖 | `AdversarialReasoningReviewerTest.onlyFreshCurrentWorkspaceResultsCanResolveAProbe` 与 `SubagentApprovalAndConsoleTest.mergeUsesReviewedRevisionAndNeverForwardsWorktreeChecks` 验证隔离结果不可冒充当前验证，尚未证明工作代理只写授权测试文件。 |
| G4 | 每条阻断问题必须带路径或观察对象、触发输入、预期、实际、复现结果和关联要求 | 部分覆盖 | `AdversarialReasoningReviewerTest.inventedVerifierTextAndUnrelatedChecksLeaveAnExplicitGapWithoutLooping` 拒绝虚构验证与无关检查，触发条件、预期和实测的语义对应尚未逐项验证。 |
| G5 | 对关键反例做双向确认。在适用场景下分别检查旧行为、新行为与独立正常对照 | 待验证 | `AdversarialReasoningReviewerTest.onlyFreshCurrentWorkspaceResultsCanResolveAProbe` 仅校验命令来源及时效，缺少同一反例在修前、修后及正常对照下的三组复核。 |
| G6 | 复核异常、超时和不可用单独记录，沿用既有风险策略决定是否继续 | 部分覆盖 | `AdversarialReasoningReviewerTest.missingOrContradictoryChallengesNeverMeanReviewPassed` 与 `cancelledUnavailableAndBudgetLimitedReviewsCannotLaunchWork` 覆盖异常回复、取消、不可用及预算耗尽，真实超时未实测。 |
| G7 | 用问题 ID、候选版本和失败签名合并重复意见。返回给实现者时同时附最小复现 | 部分覆盖 | `IndependentCodeReviewerTest.cleansIssuesDeduplicatesPlaceholdersAndFailsOpenDeterministically` 验证单次回复去重，尚无三个复核者按问题、版本和失败签名联合去重的证据。 |
| G8 | 以故障检出率、正确补丁误拦率、额外耗时和每个有效发现的成本决定是否扩大默认范围 | 待验证 | `AgentRunServiceTest.mapReduceAndAdversarialReviewConsumeTheSameBudgetAndAppearOnceInRunTotals` 仅核算调用和预算，尚未对照纯静态与带实验复核的检出、误报和成本。 |

## H 浏览器操作与结果

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| H1 | 先判断问题属于逻辑、交互、外观还是跨端输入。按要求选择单测、组件测试、真实浏览器或桌面验证 | 部分覆盖 | `BrowserIntegrationTest.readsLayoutAndVerifiesThreeViewportsWithoutArbitraryScripts` 验证布局测量和遮挡检查，尚未实测模型按交互问题或逻辑问题选择证据。 |
| H2 | 为每条关键交互记录起始状态、动作、期望和实际观察。操作成功与业务结果分开 | 已验证 | `BrowserIntegrationTest.separatesACompletedClickFromFailedSaveAndSuccessfulRetry` 在本地浏览器模拟首次保存返回 500，核对报错和输入保留，再次提交返回 200 且页面显示成功。 |
| H3 | 关联用户动作、请求数量、响应与最终状态。排除预检请求、后台刷新和预期中的负向请求 | 部分覆盖 | `browser-snapshot.test.mjs` 的“清空当前标签诊断不删除其他标签记录，按方法过滤排除预检与后台读取”验证请求过滤，快速双击只产生一次写入尚待实测。 |
| H4 | 等待业务状态变化或明确事件，限制等待预算。超时保留最后一次可见状态和待完成请求 | 部分覆盖 | `browser-snapshot.test.mjs` 的“等待指定方法的响应排除预检，超时保留当前标签待响应状态，停止后不再观察”验证等待及超时，短暂提示消失后的持久化结果尚未验证。 |
| H5 | 对可见性问题组合几何、命中测试、滚动、焦点与截图。固定视口、缩放和字体条件 | 部分覆盖 | `BrowserIntegrationTest.readsLayoutAndVerifiesThreeViewportsWithoutArbitraryScripts` 覆盖 390、768、1440 像素下的布局、焦点和命中，`thread-scroll-smoke.mjs` 实测 Chromium 和 Electron，200% 缩放及缺字体待测。 |
| H6 | 将截图、页面 URL、标签页、会话、构建或运行版本和时间关联。更新代码后刷新并确认新版本已加载 | 部分覆盖 | `BrowserSubagentToolTest.separatesClickExecutionFromPageOutcomeAndKeepsScreenshotOnItsOwnTab` 验证截图与标签对应，代码热更新后能否排除旧构建截图尚待验证。 |
| H7 | 在用户接管和归还后重新取页面状态。保留已有敏感内容屏蔽和权限范围 | 已验证 | `BrowserIntegrationTest.takeControlPersistsAcrossNavigationAndStopsOnTrustedStopButtonClick`、`browser-snapshot.test.mjs` 归还控制用例与 `BrowserParallelAndStopTest.stopTabRoutesToOwningLaneWithoutPausingUnrelatedLanesAndPreservesOwnershipTabs` 覆盖跨页接管、旧引用失效和分标签停止，限本地页面与模拟会话。 |
| H8 | 按能力分层降级。缺视觉模型、缺浏览器、缺桌面集成分别说明可验证部分 | 部分覆盖 | `BrowserToolTest.corruptedScreenshotDegradesToTextWithoutBrokenImageAttachment` 与 `realBackendReportsAReasonInsteadOfThrowingWhenTheRuntimeIsMissing` 验证截图损坏及运行时缺失提示，独立视觉模型与附件降级链路未完整实测。 |

## I 代码定位和安全编辑

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| I1 | 按真实任务标注最小相关文件集，允许多个可行解。区分读到、正确定位、确实改对 | 待验证 | `PreFlightLocatorTest` 有定位样例，未见真实任务逐题标注可行文件集，并统计前 1、3、6 名命中与首个有效编辑轮次。 |
| I2 | 解析错误栈中的仓库相对路径、文件行号、测试名和路由，区分直接证据与普通关键词 | 部分覆盖 | `PreFlightLocatorTest` 验证明确路径、栈帧行号和包名优先于同名噪声，路由、测试替身及文档代码块的混合排序待测。 |
| I3 | 对没有英文标识符的中文问题，从用户给出的可见文案、错误码、翻译键和界面入口追到处理器 | 部分覆盖 | `PreFlightLocatorTest` 从中文按钮文案经翻译键定位实现和测试，无精确文案时能否追到加载状态释放点待测。 |
| I4 | 将真实符号定义、调用方和测试候选与文本搜索对照。无语言服务时保留回退路径 | 部分覆盖 | `CodeIndexAndGraphTest` 覆盖定义、调用方和测试，`PreFlightLocatorTest` 覆盖文本回退。缺少关闭 LSP 后跨包同名函数的导入消歧对照。 |
| I5 | 只在有必要时沿调用链向外扩展一步。重点检查公开签名、消费者与现有断言 | 部分覆盖 | `CodeIndexAndGraphTest` 验证沿调用关系找到消费者和间接测试，公开签名与局部改名能否按需扩展、漏改率如何尚未测量。 |
| I6 | 根据文件版本和行区间判断是否需要重读。档案只返回片段时记录实际交付范围 | 部分覆盖 | `ReadFileToolTest`、`EditFileToolTest` 验证版本变化和未读区间阻止编辑，归档截断后是否仅记录实际交付片段待核。 |
| I7 | 编辑前碰到锚点漂移就局部刷新和重新定位。存在多个候选时用上下文或符号消歧 | 部分覆盖 | `AnchoredEditAndTransactionTest`、`ApplyPatchToolTest`、`MoveFileToolTest` 覆盖锚点漂移、CRLF、重复文本、多文件冲突回滚和仅改大小写。中文与 UTF-8 BOM 组合待测。 |
| I8 | 生成最终差异时分开会话前已有改动、Agent 新增改动和执行中外部变化 | 部分覆盖 | `RunSnapshotServiceTest`、`GitWorktreesTest` 覆盖用户后续改写、越界路径及同行冲突，最终差异能否逐项区分原有、代理和外部改动待核。 |

## J 长任务、纠偏与重启

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| J1 | 保留可重建的当前目标、禁止项、已否决方案、未完成项、当前检查、等待中的任务及关键证据引用 | 部分覆盖 | `ContextCompactorTest` 连续三次压缩保留约束、失败路径、改动和检查，`ContextPinsTest` 覆盖待完成命令与归档引用。真实模型续做动作待验。 |
| J2 | 对已有限额分别测边界，优先保留未解决的冲突和用户禁止项。溢出时提供完整记录引用 | 已验证 | `ContextPinsTest` 对 8 条限制、40 个文件、6 次检查分别测少一项、满额和超一项，保留唯一禁令与失败，溢出标记和历史查询提示可追溯。 |
| J3 | 给中途追问和纠偏区分作用范围。引入新要求时保留与之兼容的旧任务，冲突时记录谁替代谁 | 部分覆盖 | `ContextPinsTest` 保留原始目标、中途取消及重复纠偏，尚未验证重启后对兼容追问和被替代需求的逐项执行。 |
| J4 | 将测试结果与来源版本绑定，摘要只存关键结论和可恢复引用 | 部分覆盖 | `ContextPinsTest` 验证写后旧检查过期、跨目录通过不能清除失败及归档引用保留。缺失原日志时能否自动降级待测。 |
| J5 | 对失败路径保存触发条件和失效条件。环境变化后允许重试 | 部分覆盖 | `ContextPinsTest` 验证失败路径跨压缩保留、后续成功可清除。缺少按 Node 安装状态变化决定重试的对照。 |
| J6 | 分离已证实项目约定、临时环境事实、模型猜测和用户个人偏好。持久化前去除敏感信息和短期事实 | 部分覆盖 | `PersistentMemoryAndSkillSynthesisTest` 覆盖用户纠偏、临时失败与猜测过滤、敏感信息清理和仓库隔离。项目约定与个人偏好的分类边界待测。 |
| J7 | 恢复时对照当前分支、工作区差异、后台任务与最后确认事件。任何未确定的副作用先查状态 | 部分覆盖 | `recovery-smoke.mjs` 验证两会话先后审批、进程被强制终止、独立恢复、写入只执行一次和事件补发。`RunStateTrackerTest` 还验证新任务租约不会被旧任务扫描释放。切分支后存在未确认外部副作用的情况待测。 |
| J8 | 对长上下文回归分别测原对话、压缩一次、压缩三次和进程重启。固定输入事件与预期动作 | 待验证 | `ContextCompactorTest` 与 `RecoveryAndTimeTravelIntegrationTest` 分别测压缩和重启，未见同一输入下原对话、一次、三次压缩及重启四组动作与可读性对照。 |

## K 子代理协作与合并

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| K1 | 派工前区分独立工作、先后依赖和同一文件的竞争写入。并行收益未知时保留串行路径 | 部分覆盖 | `AgentScopeTest`、`UnifiedSubagentIntegrationTest` 覆盖路径重叠和共享写入互斥。接口未定时先只读、待确认再并行的依赖调度待测。 |
| K2 | 给子任务携带固定基线、允许路径、真实目标、禁止项、已定接口和交付断言。交接只保留必要内容 | 部分覆盖 | `GitWorktreesTest`、`AgentScopeTest`、`SubagentDualModeAndDepthTest` 覆盖基线、可写范围和精简交接。未见逐个子任务回放核验用户禁令、接口和验收断言。 |
| K3 | 以主工作区的实际起点核对子工作树。区分用户未提交内容与子代理新增差异 | 已验证 | `GitWorktreesTest`、`UnifiedSubagentIntegrationTest` 验证未提交改动随基线带入，交接仅合入新增差异，预览过期或冲突时阻止部分写入。 |
| K4 | 等待与取消时标记任务依赖和所有者，使用现有消息通道纠偏。处理迟到结果 | 部分覆盖 | `SubagentApprovalAndConsoleTest`、`UnifiedSubagentIntegrationTest` 覆盖在线纠偏、父任务取消后丢弃迟到成功及拒绝合入。两轮返工乱序返回待测。 |
| K5 | 交付清单同时保留基线、候选版本、真实改动文件、实际检查和未覆盖项 | 部分覆盖 | `SubagentApprovalAndConsoleTest`、`GoalExecutionPolicyTest` 核对实际路径、预览版本和检查记录，空差异按只读发现或缺实现分类及未覆盖项待验。 |
| K6 | 合入前重新确认主分支与预览基线。文本无冲突时仍检查共享类型、路由、字段语义 | 部分覆盖 | `GitWorktreesTest`、`SubagentApprovalAndConsoleTest` 验证同提交换分支和过期预览阻止合入，文本可合并但字段可空性冲突的契约检查待测。 |
| K7 | 合入后的证据绑定新的主工作区版本。受影响检查重新执行，未受影响部分需要能证明才能复用 | 部分覆盖 | `SubagentApprovalAndConsoleTest` 验证不沿用子工作树检查，`AgentLoopTest` 核验变更项目证据。两个子树各自通过但合并后接口失败的完整流程待测。 |
| K8 | 以根任务统一归集父子代理、浏览器、复核和压缩的成本。共享预算，保留最后一次集成验证需要的余量 | 部分覆盖 | `AgentRunServiceTest`、`GoalExecutionPolicyTest` 覆盖父子用量归集、共享预算和复核收尾预留。浏览器等全路径成本及单、多代理实测通过率、耗时与人工决策对照待补。 |

## L 模型与工具协议

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| L1 | 每套端点侧重测真实能力。分别记录流式工具参数、并行 tool call、图像、长输入、可用推理选项和错误形态 | 部分覆盖 | `ModelCapabilityDiscoveryTest`、`ProviderReplayFixtureTest` 检查端点隔离、超时过期和推理选项降级。尚缺逐端点的真实长输入、图像和并行工具实测。 |
| L2 | 对同一组编辑任务比较当前工具组合和更精简的首轮工具组合。保留发现并启用延迟工具的路径 | 部分覆盖 | `AgentRunServiceTest` 检查精简首轮工具、直接启用延迟工具和重启恢复。未同题对比工具误选、无效参数、首次有效编辑和最终通过率。 |
| L3 | 将读取、定位、精确编辑、多文件补丁和恢复失败的提示按真实错例分别评估 | 部分覆盖 | `CreateFileToolTest`、`EditFileToolTest`、`ApplyPatchToolTest` 覆盖已有文件保护、锚点失配后重读和多文件回滚。未按提示版本统计纠错动作数。 |
| L4 | 路由实验单独比较全程同模型、规划与执行分离、失败后提升模型三种策略 | 部分覆盖 | `PhaseRoutingModelClientTest` 验证规划、执行与失败后重新规划。尚缺同预算三种策略对照，以及缺工具时避免无效切换的实测。 |
| L5 | 压缩策略按端点能力比较当前文本交接、结构化状态恢复以及供应商支持的原生压缩。先离线验证兼容 | 部分覆盖 | `ContextIntegrityTest`、`ContextCompactorTest` 检查连续压缩后的用户约束、验证状态和未读工具结果。供应商原生压缩和跨端点迁移待测。 |
| L6 | 为工具流中断、半段 JSON、重复回调、错误图片、限流和网络恢复做协议回放 | 部分覆盖 | `ProviderReplayFixtureTest`、`ModelTransportAcceptanceTest`、`ToolImageLoopTest`、`ToolExecutorJournalTest` 覆盖断流、残参、重复调用、限流、取消和坏图降级。尚未核验真实模型会否误称看过缺失图片。 |
| L7 | 检查授权范围在工具重试、代理委派、MCP 重新连接与会话恢复后是否仍一致 | 部分覆盖 | `AgentRunPreparationTest`、`CodingWorkflowEndToEndTest`、`McpPermissionsTest` 检查只读禁写、自定义验证命令受控及执行前撤权。委派、重试、重连和续跑的完整授权链待测。 |
| L8 | 按请求分解时间与成本。单独统计首字时延、工具等待、用户等待、模型生成、重试退避、验证和复核 | 部分覆盖 | `AgentRunServiceTest`、`CacheAccountingTest`、`ModelRuntimeSettingsTest` 覆盖请求用途、重复计费防护、未知价格和首字时延记录。用户等待、工具等待与退避耗时尚未完整拆分。 |

## M 评测口径和对照实验

| 编号 | 检查目标 | 结论 | 用例与边界 |
|---|---|---|---|
| M1 | 在改动前固定提交、测试夹具、环境与模型配置。保留原始任务措辞和超时策略 | 部分覆盖 | `runner.test.mjs`、`metrics.test.mjs` 校验夹具、任务、环境和模型配置指纹，区分组合变更。尚未固定本轮真实模型的单因素对照。 |
| M2 | 为 A 至 F 先建立可确定判分的故障样本和对照组，模拟正常、失败、取消、缺工具和缺证据 | 部分覆盖 | `CodingWorkflowEndToEndTest`、`RecordHypothesisToolTest` 覆盖失败、取消、缺工具和缺证据。`runner.test.mjs` 检查实际故障注入。尚缺 A 至 F 全部故障与正常对照的统一报告。 |
| M3 | 用真实任务分层。建议先做 30 题，包括 6 道单模块、6 道跨端、5 道根因、5 道多轮纠偏、4 道合并、4 道恢复 | 待验证 | `reference-verifier.test.mjs` 可检查现有夹具的初始失败和参考解通过。未见建议的 30 题分层集及调参与保留题划分。 |
| M4 | 基线与候选按任务交错运行。建议每题至少 3 次独立起点，作为稳定性起步样本 | 部分覆盖 | `runner.test.mjs`、`metrics.test.mjs` 校验独立会话、重复轮次和逐题胜负。旧归档有 12 题各 3 次尝试，本轮尚未交错运行基线与候选。 |
| M5 | 第一指标为外部验收通过率，同时看运行完成且通过、误放、误拦和未观察比例 | 已验证 | `metrics.test.mjs` 和 [历史矩阵](multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/per-task-matrix.json) 核对旧候选外部通过 24/40、严格完成 23/40、正常结束但未通过 14/37。未观察、取消与明确误拦分计，仅验证统计口径。 |
| M6 | 对每个失败补丁定位第一个可改进的决策点。保留当时输入、工具、候选动作、实际观察与后果 | 部分覆盖 | `metrics.test.mjs` 按失败码和轨迹区分定位、编辑、工具与预算问题。缺逐补丁首个可改进决策、候选动作和后果的人工复核。 |
| M7 | 对错误补丁与正确补丁分别评审。按任务和语言分桶，单列人工接管、非必要提问和越界改动 | 部分覆盖 | `metrics.test.mjs` 按题、语言和仓库复算，`runner.test.mjs` 检查越界改动。缺正误补丁分组盲评和必要审批、接管、无谓追问的分别标注。 |
| M8 | 先只记新旧判断分歧，不改变是否放行。确认分歧样本后逐类启用，保留回退选项 | 待验证 | `metrics.test.mjs` 仅证明旧归档可离线观察。未见同一请求并行记录新旧放行分歧、逐类启用及回退的验证。 |
