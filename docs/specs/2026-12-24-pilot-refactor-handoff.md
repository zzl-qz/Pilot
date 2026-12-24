# Pilot 全仓分层风格重构（断网交接与续跑计划）

> 截至 2026-12-24 15:06（UTC+8），三个 Java 模块的分层重构、中文注释补充、提示词单一出处收口、防回归架构守卫与改造目标全仓违例纠偏均已验收。最新三模块全量回归共 4,859 项，4,834 项通过，25 项按平台或配置跳过，失败和错误均为 0；全仓 1,440 份主源码嵌套、红线注释与提示词单一出处守卫全部 0 违规。

## 一、分层重构阶段回顾

本轮已按自底向上的分层路线、`E:\aero-mq` 真实风格基准及全仓「取反熔断与深嵌套清零」硬标准，**100% 完成**全仓三个 Java 后端模块（1,440 个主类，含 `package-info.java` 共 1,564 个主源码 `.java` 文件）的分层重构与质量收口，并全部通过 macOS ARM64 JDK 25.0.5 编译、全量 4,833 项单元测试（含实机原生加速库与真实 Chromium E2E）、三大架构/契约守卫、前后端协议单源校验与静态终审，合入 `master` 并推送至 Gitee（`origin/master`）：

- **第一阶段 `pilot-kit`**：**100% 完成**（41 个主类，9 个包；已完成全模块取反熔断清扫，41/41 零深嵌套/零正向大块 `if`，参见 [2026-12-23-kit-refactor.md](./2026-12-23-kit-refactor.md)）。
- **第二阶段 `pilot-core`**：**100% 完成**（Wave 2A–2M 全 54 包、22/22 千行大类拆解；已完成 5 切片全模块取反熔断清扫，775/775 零深嵌套/零正向大块 `if`，最大主文件 497 行）。
- **第三阶段 `pilot-server`**：**100% 完成**（Wave 3A–3Q 全 17 波次落地，剩余 11/11 个千行大类全部拆解，含 `AgentRunService`、`GoalExecutionPolicy`、`AgentRunPreparation`、`PreFlightLocator`；已完成 7 切片全模块取反熔断清扫，624/624 零深嵌套/零正向大块 `if`）。
- **最终全仓验收与深度完善**：
  1. 修复前置审计发现的跨平台/资源清理隐患（`PipelineCommandExecutor`/`HookCommandTool` macOS Seatbelt `.sb` 清理与 `tempDir` 同步、`CoordinateSessionTool` 空白路径/Windows 反斜杠/`Integer.MIN_VALUE` 哈希边界、`MapReduceFindingParser` 空分片保护、`GeminiGenerateContentAdapter` 死导入、`ImageFiles` 私有构造）并补齐 4 组单测；
  2. 修复全量验收暴露的 `AgentRunPreparation` 反射测试兼容方法（`sessionTools`/`reviewTools`）与 `PreFlightLocatorTest` 虚拟线程回调乱序竞态；
  3. 全仓 1,440 个主类风格债与控制流深嵌套/正向大块 `if` 终审 **100% 清零**，全量测试 **4,833 run / 0 failures / 0 errors**（25 项为 OS/opt-in 基线跳过）。

---

## 二、已完成里程碑（`master` 关键提交锚点）

| 阶段 / 波次 | 涵盖模块与主要成果 | 节点提交 SHA |
| :--- | :--- | :--- |
| Stage 1 (`pilot-kit`) | 门禁精简 + `pilot-kit` 全部 9 包 41 类 | `b9067b53` |
| Stage 2 (`pilot-core`) | Wave 2A–2M 全 54 包、22 个千行大类拆解与全量门禁 | `2d76d263` .. `392f6204` |
| Wave 3A | `store`（`SqliteStore` 拆解 + 15 JDBC 仓储）、`api`/`capability`/`session.events`/`session.question` | `a18fe08b` |
| Wave 3B | `security`、`attachment`+`session.library`、`validation`+`usage`、`runtime`+`terminal` | `e5c66ad3` |
| Wave 3C | `config`+`frontend`、`mobile.connection`+`mobile.receipt`、`ssh` | `1a00dce8` |
| Wave 3D | `model`（消除 30+ 处裸写全限定名）+ `session.lookup` | `253e19bb` |
| Wave 3E | `browser`（`BrowserRuntime` / `BrowserControlService` 拆解）、`search`+`plugin`、`voice` | `9a97d612` |
| Wave 3F | `ide`、`ide.debug`、`ide.run` | `69452e77` |
| Wave 3G | `workspace`（`RunSnapshotService` / `ChangeService` 拆解）、`skill`、`ext`+`desktop` | `fdb4afb4` |
| Wave 3H | `permission`、`memory`、`compat`+`rpc` | `146d9ff3` |
| Wave 3I | `settings`、`run`（任务契约控制与恢复追踪） | `42e106cf` |
| Wave 3J | `git`（`GitWorktrees` 拆解）+ `completion` | `415fc241` |
| Wave 3K + 3L | `session.history`、`maintenance`+`observability`、`mcp`+`tool` | `c8bec661` |
| Wave 3M | `acp`、`cli`、`schedule`、`work.products` | `aa8cac81` |
| Wave 3N | `multi`（`SubagentService` 2,412L -> 484L 拆 8 协作类 + 10 工具 + 管理器）、`work.files`、`results`、启动类 | `44c90bcc` |
| Wave 3O | `coordination`（`fc75a63a`）、`pipeline`（`033dcf6a`）、`session` 根包（`27363025`，`SessionController` 984L -> 368L）、`notifications`（`5846495e`）；合入门禁 184 跑 / 0 失败 + `gen-schema` 7/7 | `5846495e` |
| Wave 3P | 3P-1 `interaction`（`71f45b66`，`InteractionHub` 拆 2 协作者）+ 3P-2 `project`/`mobile`根包/`workbench`（`194a02fa`，保留 Tier-1A `ProjectResponse`/`AgentsFile`）；联合门禁 47/47 + `gen-schema` 7/7 | `71f45b66` .. `194a02fa` |
| 前置审计修复 | `PipelineCommandExecutor`/`HookCommandTool` 沙箱 `.sb` 清理与 `tempDir` 同步、`CoordinateSessionTool` 跨平台/哈希边界、`MapReduceFindingParser` 空分片保护、`GeminiGenerateContentAdapter` 死导入、`ImageFiles` 私有构造及 4 组单测 | `d1495d2c` |
| Wave 3Q | 顶层压轴 `agent` 全 4 切片：3Q-4 `PreFlightLocator`（`5ca565cd`）、3Q-1 `AgentRunService`（`d88bba94`）、3Q-3 `AgentRunPreparation`（`a698ee00`）、3Q-2 `GoalExecutionPolicy`（`bb1c052d`）；全部 4 个千行大类拆至 <= 450L，联合门禁 425/425（3 opt-in 跳过）+ 实机原生 `NativeAgentEquivalenceTest` 2/2 | `5ca565cd` .. `bb1c052d` |
| 全仓取反熔断 (`pilot-kit`) | 全模块 41 文件控制流深嵌套（>=3）与正向大块 `if` 清零（42 -> 0 块），`pilot-kit` 26/26 全绿 | `f28d2bc2` |
| 全仓取反熔断 (`pilot-core`) | 5 切片（Core-S5/S1/S4/S3/S2，含 `VerificationLoopTracker`）775 文件清零（1,975 -> 0 块），`pilot-core` 2,676/2,676（18 OS/opt-in 跳过）+ 三大守卫 17/17 | `b3a0002e` .. `b80dda8a` |
| 全仓取反熔断 (`pilot-server`) | 7 切片（Server-S1..S7 含 `agent`）624 文件清零（1,231 -> 0 块），全仓 1,440/1,440 主类 0 命中 | `fb78094c` .. `08e5e0da` |
| 最终验收修复 | 补回 `AgentRunPreparation` 反射测试兼容方法 `sessionTools`/`reviewTools`（`f405b402`，`WorkProductsApiTest` 4/4）；消除 `PreFlightLocatorTest` 虚拟线程回调顺序竞态（`0933b5de`）；三模块全量 **4,833 跑 / 0 失败 / 0 错误** + 终审风格债/深嵌套全 0 | `f405b402` .. `0933b5de` |
| 中文注释补充 | 说明三个模块里容易误读的操作顺序、失败处理和边界条件，逐文件核对代码与字面量 | `f0a526b0` .. `fa5ad4f4` |
| 历史审查缺陷修复 | 修复 `WorkspaceDirectoryDiff` 大目录误报删除项（`10d1134a`）与 `SubagentServiceRegistry` 多层子代理取消遗漏（`388c34fb`） | `10d1134a` .. `388c34fb` |
| 提示词单一出处收口与全仓违例纠偏 | 3 切片迁回 61 份新模板（合 1 份，现存 156 份 / 25 目录）并接入 `PromptLibrary` 热覆盖；2 切片修复全仓中断位丢失、YAML DoS、静默吞异常、Linux `ss` 端口降级与 `Checks`/路径细节；Step 4 落地 `PromptSingleSourceArchitectureTest`、`PromptLibraryTest` 全模板遍历校验与 `prompts/README.md` 同步 | `c63a635a` .. `448ddab9` |

---

## 三、公司续跑待办清单（从 `master` 最新节点直接接着干）

拉取最新 `master` 后，严格按下面 3 步推进，每步单独跑通门禁再提交推送：

### 步骤 1：Wave 3P（L18–L19 非 `agent` 收尾，4 包 8 个文件，~1,213 行）

可拆为 2 个互不重叠的切片并行推进：

- [x] **切片 3P-1：`com.pilot.server.interaction`（2 个文件 + `package-info.java`）** (`71f45b66`)
  - 目录：`pilot-server/src/main/java/com/pilot/server/interaction/`
  - 文件：`InteractionHub.java`（478L -> 205L，拆出 `InteractionHubStreamBroker` 348L、`InteractionHubNotifier` 129L）、`InteractionController.java`（39L）、`package-info.java`（保留）
  - 契约保护：保留 `InteractionController` 类名与全部 `@*Mapping` 方法名/路径/动词
  - 验收测试：`com/pilot/server/interaction/*Test` + 三大守卫 + `gen-schema --check`（已通过）

- [x] **切片 3P-2：`project` -> `mobile`（根包）+ `workbench`（6 个文件 + 3 个 `package-info.java`）** (`194a02fa`)
  - **严格按依赖自底向上**：先 `project`，再 `mobile` 根包与 `workbench`（**切勿触碰已重构的 `mobile/connection/` 与 `mobile/receipt/`**）
  - 文件清单：
    - `project/ProjectController.java`（389L）
      - **硬保护 Tier-1A `config/schema-types.json` 记录（必须原封不动留在 `ProjectController.java` 内）**：`ProjectResponse`、`AgentsFile`
      - 保留全部 `@*Mapping` 端点方法名与路由
    - `mobile/MobileValidationController.java`（45L）、`mobile/MobileWorkbenchController.java`（101L）
    - `workbench/WorkbenchSnapshotController.java`（39L）、`workbench/WorkbenchSnapshotResponse.java`（23L）、`workbench/WorkbenchSnapshotService.java`（77L）
  - 验收测试：`com/pilot/server/project/*Test,com/pilot/server/mobile/*Test,com/pilot/server/workbench/*Test` + 三大守卫 + `gen-schema --check`

---

### 步骤 2：Wave 3Q（顶层压轴 `com.pilot.server.agent`，37 个文件，4 个千行大类）

> 架构红线：`PackageDependencyTest.nothingDependsOnTheAgentAssembly` 规定 `pilot-server` 内任何包都不能依赖 `agent`，`agent` 是最顶层装配包。
> 目录：`pilot-server/src/main/java/com/pilot/server/agent/`
> 建议按 4 个**文件严格互斥、新建协作类前缀互斥**的切片并行推进（`agent/package-info.java` 仅归 3Q-1 维护）：

- [x] **切片 3Q-1：`AgentRunService` 千行大类专班（8 文件 + `package-info.java`）** (`d88bba94`)
  - 文件清单：
    - **`AgentRunService.java`（2,528L -> 419L，拆出 10 个 `AgentRunService*` 协作类 <= 406L，全部裸写全限定名改标准 `import`）**
    - `RunExtensions.java`（233L）、`SessionQueue.java`（202L）、`RunUsageAccumulator.java`（83L）、`RunHandle.java`（81L）、`BudgetProgress.java`（33L）、`QueuedMessageCodec.java`（31L）、`ExecutionRunContext.java`（16L）、`package-info.java`
  - 新建协作类命名隔离前缀：`AgentRunService*` / `SessionQueue*`
  - 验收测试：`AgentRunServiceTest,AgentRunTaskControlTest,BackgroundCommandRunTest,NotificationHooksIntegrationTest,QueuedMessageCodecTest,RequestTotalsIntegrationTest,ServerCodingWorkflowIntegrationTest,SessionQueueTest,Wave1AgentLoopUpgradeTest` + 三大守卫 + `gen-schema --check`（138/138 通过）

- [x] **切片 3Q-2：`GoalExecutionPolicy` 千行大类专班（10 文件）** (`bb1c052d`)
  - 文件清单：
    - **`GoalExecutionPolicy.java`（2,458L -> 391L，拆出 11 个 `GoalExecution*` 协作类 <= 448L，消除 25+ 裸写全限定名与 `Objects.requireNonNull`/`LoggerFactory`）**
    - `GoalEvidence.java`（585L -> 439L）、`InvestigationTracker.java`（554L -> 422L）、`E2eRuntimeAdapters.java`（544L -> 170L）—— 均已拆至 < 500L
    - `GoalE2eEvidence.java`（421L）、`AutoContinuePolicy.java`（364L，**完整保留 `sealed` 密封继承层级**）、`GreenCheckpointManager.java`（359L）、`RunArtifactValidationTracker.java`（324L）、`E2eReportController.java`（206L，保留全部 `@*Mapping` OpenAPI 签名）、`RunValidationRecorder.java`（164L）
  - 新建协作类命名隔离前缀：`GoalExecution*` / `GoalEvidence*` / `InvestigationTracker*` / `E2eRuntime*`
  - 验收测试：`ArtifactVerificationRunTest,AutoContinuePolicyTest,E2eReportControllerTest,FullStackE2eAutonomyIntegrationTest,GoalEvidenceTest,GoalExecutionPolicyTest,GoalModelEvaluationTest,GreenCheckpointManagerTest,HeterogeneousReviewRoutingTest,InvestigationDisciplineVerificationTest,InvestigationTrackerTest,RunValidationRecorderTest` + 三大守卫 + `gen-schema --check`（189 run / 0 fail）

- [x] **切片 3Q-3：`AgentRunPreparation` 千行大类专班（10 文件）** (`a698ee00` + `f405b402`)
  - 文件清单：
    - **`AgentRunPreparation.java`（1,963L -> 414L，拆出 9 个 `AgentRunPrep*` 协作类 <= 450L，并保留 `sessionTools`/`reviewTools` 反射测试接缝）**
    - `SessionContextMaintenance.java`（375L）、`ContextMentionResolver.java`（363L）、`CompactionStateCollector.java`（204L）、`ProjectRuleLoader.java`（197L）、`AgentProfilesController.java`（159L）、`AgentProfileService.java`（64L）、`PreparedRunContext.java`（24L）、`DeferredToolRegistry.java`（25L）、`SessionPrefixSnapshot.java`（12L）
  - **硬保护 Tier-1A `config/schema-types.json` 记录（已原封不动留在 `AgentProfilesController.java` 内）**：`ProfilePayload`、`ProfilesResponse`；同时保留 `AgentProfilesController` 全部 `@*Mapping` OpenAPI 签名
  - 新建协作类命名隔离前缀：`AgentRunPrep*` / `ContextMention*` / `SessionContext*`
  - 验收测试：`AgentProfilesApiTest,AgentRunPreparationTest,CompactionStateCollectorTest,DeferredToolRegistryTest,LaunchOptionsTest,ProjectRuleLoaderTest,ProjectRuleScopeTest` + 三大守卫 + `gen-schema --check`（100/100 通过）

- [x] **切片 3Q-4：`PreFlightLocator` 千行大类与仓库定位专班（9 文件）** (`5ca565cd` + `0933b5de`)
  - 文件清单：
    - **`PreFlightLocator.java`（1,839L -> 224L，拆出 7 个 `PreFlight*` 协作类 <= 358L，将内部私有 `record` 转为 `@Getter` POJO，消除 `LoggerFactory`）**
    - `ChineseDomainAnchors.java`（588L -> 391L）、`RepositoryContext.java`（588L -> 445L）、`MonorepoWorkspaceScanner.java`（587L -> 414L）—— 均已拆至 < 500L
    - `CargoProjectHint.java`（135L）、`SearchHistoryTool.java`（102L）、`RepositoryBriefCache.java`（69L）、`WorkspaceOverviewTool.java`（65L）、`ReadTaskHistoryTool.java`（53L）
  - **硬保护 Tier-1B `BoundTool` 反射契约记录（原样保留 `record`）**：`ReadTaskHistoryTool.Args`、`SearchHistoryTool.Args`
  - 新建协作类命名隔离前缀：`PreFlight*` / `ChineseDomain*` / `RepositoryContext*` / `MonorepoWorkspace*`
  - 验收测试：`CargoProjectHintTest,ChineseDomainAnchorsTest,NativeAgentEquivalenceTest,PreFlightLocatorTest,ReadTaskHistoryToolTest,RepositoryBriefCacheTest,RepositoryContextTest,WorkspaceOverviewToolTest` + 三大守卫 + `gen-schema --check`（全绿，含实机原生库 `NativeAgentEquivalenceTest` 2/2）

---

### 步骤 3：最终全仓三模块验收、风格债与深嵌套清零审计（2026-12-24 实机验收通过）

- [x] 全量三模块编译与测试（macOS ARM64 JDK 25.0.5 + 实机 `libpilot_core_native.dylib` + 真实 Chromium）：
  - `pilot-kit`：**26 run, 0 failures, 0 errors, 0 skipped**
  - `pilot-core`：**2,676 run, 0 failures, 0 errors, 18 skipped**（6 `ContainerIsolationIntegrationTest` opt-in、6 `OsSandboxTest` + 5 `RunCommandToolTest` 非 macOS 平台项、1 `PreviewBenchmarkTest` opt-in）
  - `pilot-server`：**2,131 run, 0 failures, 0 errors, 7 skipped**（3 `GoalModelEvaluationTest` opt-in、1 `BrowserRuntimeTest`、1 `SessionSandboxExecutionTest` Windows 专用、1 `EventReplayBenchmarkTest` 与 1 `SessionEventLoadTest` opt-in；含 `RealChromiumJourneyE2eTest` 2/2、`NativeAgentEquivalenceTest` 2/2、`WorkProductsApiTest` 4/4、全 61 项 `@WindowsJdkLoopbackSensitive` 实机通过）
  - **三模块合计：4,833 run, 0 failures, 0 errors, 25 OS/opt-in 基线跳过**
- [x] 三大架构/契约守卫全绿：`PackageDependencyTest`（13/13）、`RegexSafetyArchitectureTest`（2/2）、`SchemaContractRoundTripTest`（2/2）
- [x] 前后端协议单源校验全绿：`node scripts/gen-schema.mjs --check`（7/7 同步）
- [x] 全仓三模块主源码风格债与控制流嵌套终审扫描清零（覆盖 `pilot-kit` 41 + `pilot-core` 775 + `pilot-server` 624 = **1,440 个主类** / 含 `package-info.java` 共 **1,564 个 `.java` 文件**）：
  - `>= 1,000` 行大类数 = **0**（全仓 33/33 个千行大类全部拆完），`> 500` 行主文件数 = **0**（全仓最大主文件 `ServiceHarness.java` **497L**）
  - `Objects.requireNonNull` = **0**
  - `LoggerFactory.getLogger` / `System.getLogger` = **0 违规**（仅 `pilot-core/.../runtime/ExecutablePath.java:27` 1 处允许的纯 JDK JEP 458 引导类）
  - `// 已遵守 Clean Code 规范版本：v1.0` 机械头 = **0**
  - `// ====` / `// ----` 大横线 = **0**
  - `@RequiredArgsConstructor` / `@Data` / `@Value`(Lombok) / `@Builder` / 多余构造注解堆叠 = **0**
  - 通配符导包 `import ...*;` = **0**；未用导包 / 死导入 / 未用 `@Slf4j` = **0**；`private record` = **0**；非工具/非 `sealed` 类多余 `final class` = **0**
  - 行内裸写全限定类名 = **0 违规**（仅 `pilot-core/.../model/CanonicalJson.java:12` 1 处允许的同名类桥接）
  - `@RestController` 方法级 `@*Mapping` 间距超限（`>= 180` / `220` 字符）= **0**
  - 全仓控制流深嵌套（`>= 3` 层）= **0 块**，正向大块 `if` 包裹（`>= 4` 行）= **0 块**（`pilot-kit` 41/41、`pilot-core` 775/775、`pilot-server` 624/624 全部 0 命中）
- [x] 已将本文档状态更新为 `已验收` 并勾选全部待办项，中文提交并推送 `master` 至 `origin`（Gitee；本机仅配置 `origin` 远端，未配置 `github`）

---

### 步骤 4　补齐三个模块的中文注释

本轮从 `2472cb7d` 开始，只改了 1,238 份 Java 主源码的注释和排版。审查时可以从下面三处看起。

- [GeminiGenerateContentAdapter](../../pilot-kit/src/main/java/com/pilot/kit/provider/gemini/GeminiGenerateContentAdapter.java) 解释密钥为什么放进请求头，以及如何避免模型名里的 `models/` 被拼两次。
- [BrowserToolExecutor](../../pilot-core/src/main/java/com/pilot/core/browser/BrowserToolExecutor.java) 解释点击提交后截图失败时，为什么要先看页面再决定下一步。表单可能已经提交，直接重试会重复操作。
- [GoalExecutionReviewer](../../pilot-server/src/main/java/com/pilot/server/agent/GoalExecutionReviewer.java) 说明核验期间用户改了要求怎么办，以及如何区分引用编号有误和确实缺少验证。

前后两次都用同一份脚本扫描三个模块的主源码，排除 `package-info.java`。方法头覆盖率不计简单取值和短转发等方法。下表的长方法指方法体至少 15 行，步骤说明按独立成行的中文注释计数。

| 模块 | 修改文件 | 方法头中文说明覆盖率 | 独立步骤说明行数 | 体内没有中文说明的长方法 |
| --- | ---: | ---: | ---: | ---: |
| `pilot-kit` | 29 | 22.3% → 84.3% | 28 → 135 | 26 → 0 |
| `pilot-core` | 658 | 21.2% → 80.8% | 893 → 4,058 | 1,745 → 0 |
| `pilot-server` | 551 | 19.2% → 71.5% | 594 → 3,335 | 1,343 → 0 |
| **合计** | **1,238** | **20.3% → 76.6%** | **1,515 → 7,528** | **3,114 → 0** |

另用 JDK 25 的 `javac` 解析全部方法，包括匿名类回调和枚举里的方法。按修改后的实际行数计算，3,944 个长方法都有独立的中文步骤说明。逐一比对 1,564 份 Java 源文件，排除注释和空白后，所有词法单元及其原文都与原提交一致。最长文件为 `ServiceHarness.java`，共 500 行。1,440 份非包说明文件的嵌套、注释格式和接口注解间距检查均通过。

**全量回归与验证范围**

在 macOS ARM64、JDK 25.0.5 上离线运行三模块 Maven 测试。共收集 4,825 项，**4,800 项通过，25 项按平台或配置跳过，失败和错误均为 0**。`pilot-kit` 通过 26 项，`pilot-core` 通过 2,650 项、跳过 18 项，`pilot-server` 通过 2,124 项、跳过 7 项。

其中浏览器集成测试 18 项、真实 Chromium 端到端测试 2 项、原生库一致性测试 2 项、架构及契约检查 17 项均通过。`node scripts/gen-schema.mjs --check` 确认 7 份生成文件一致。路径、命令解释器和工具链查找沿用现有跨平台逻辑，测试模拟了 Windows 和 Linux 的路径与运行环境，本轮未在这两个系统上实机运行。

**测试环境对结果的影响**

本轮从空的 Java 构建目录编译。旧的增量构建还会加载四个已不在源码中的测试类。其中 `GeminiGenerateContentAdapterTest` 换过包名，旧包里的 4 项会重复执行。`DevFlowEngineTest`、`LedgerRecordingMiddlewareTest` 和 `ToolPipelineTest` 早在 `541d8654` 就已删除，旧构建目录里还留着 8 项。步骤 3 的历史记录保留原统计，本轮按现有源码计数。

全量测试使用项目原生库，并移除 Codex 为子进程注入的 Git 配置和随附的 `rg` 路径。保留这两项环境设置时，原提交和本轮都出现 9 项 Git 测试失败和 1 项大文件搜索测试失败。另行关闭原生库、只用外部 `rg` 时，两版也都未通过子目录 `.gitignore` 用例。

**审查中发现的两个问题**

两项都用原提交和本轮源码分别复现，结果一致。本轮只补充说明，保留现有行为。

- [WorkspaceDirectoryDiff.compute](../../pilot-server/src/main/java/com/pilot/server/session/history/WorkspaceDirectoryDiff.java) 在左侧超过 4,000 个文件时跳过右侧扫描。两边各有 4,000 个相同文件时差异为零，增至 4,001 个时误报 100 个删除项。（已于 `10d1134a` 修复）
- [SubagentServiceRegistry.cancelDescendants](../../pilot-server/src/main/java/com/pilot/server/multi/SubagentServiceRegistry.java) 查第一层时就把更深层的编号记为已访问。在三层子任务的独立测试中，只有第一层收到了取消信号。（已于 `388c34fb` 修复）

---

### 步骤 5　提示词单一出处收口、防回归架构守卫与改造目标全仓违例纠偏（2026-12-24 实机验收通过）

本轮围绕「提示词单一出处收口」与「改造目标 8 维度审计违例清零」完成 6 笔原子提交（`c63a635a` .. `448ddab9`）：

1. **提示词单一出处全面收口（3 个互斥切片）**：
   - `pilot-core`（`2452fd91`）：新增 23 份并合并 1 份模板（`approval/`、`completion/`、`compact/`、`model/text-tool-protocol.md`、`loop/`），13 份核心源码全部改经 `PromptLibrary` / `LoopPromptCatalog` 渲染；`AdversarialReasoningReviewer` 取消 `classpathOnly()` 静态缓存以支持外部热覆盖；`TextToolCallProtocol` 独立读模板规避 `model <-> prompt` 循环依赖。
   - `pilot-server` 代理与编排层（`5c2bc9d9`）：新增 24 份模板（`goal/`、`mode/`、`browser/ego-protocol.md`、`subagent/`、`delegation/`、`context/task-contract.md`、`session/next-step-suggestion.md`），覆盖 `agent`/`multi`/`coordination`/`run` 13 份主源码。
   - `pilot-server` 入口与工作台层（`c63a635a`）：新增 14 份模板（`ide/`、`mapreduce/`、`schedule/`、`surface/`、`workbench/`、`context/task-capsule-handoff.md`），覆盖 `ide`/`pipeline`/`schedule`/`cli`/`acp`/`work` 10 份主源码。
   - 收口后 `pilot-core/src/main/resources/prompts/` 共维护 **156 份** `.md` 模板（不含 `README.md`），分布于 **25 个**目录。
2. **改造目标全仓审计违例纠偏（2 个互斥切片）**：
   - `pilot-core`（`21d8ea97`）：修复 `PlaywrightBackendProcess`（2 处）、`LocalExecutionBackend`、`RunCommandExecutor` 4 处中断位丢失；统一 `AgentLoopVerificationGate` 跨平台相对路径 `/` 分隔符；`E2eAcceptanceSpec` 与 `RunE2eSpecTool` 改用 `Checks`；补齐 5 组单测。
   - `pilot-server`（`80e7ecfa`）：为 `PipelineStore` / `SelectorStore` 增加 256 KB 文件体积上限与 `Frontmatter.loaderOptions(256 * 1024)` + `SafeConstructor` 防 YAML DoS；修复 `NativeWorkspaceLauncher` 中断位丢失；消除 `InterruptedRunRecovery`、`GitWorktreeHandoff`、`GitWorktrees`、`GitWorktreeProcess`、`ShadowGitSupport` 全部 8 处静默空 `catch`；为 `PortConflictResolver` 增加 Linux `ss -ltnp` 端口探测降级；统一 `AgentRunServiceLifecycle` 中文日志并更新 `pilot-server/pom.xml` 过时注释；新增 `YamlStoreSecurityTest` 并扩展 `PortConflictResolverTest`。
3. **防回归架构守卫与文档收尾（`448ddab9`）**：
   - 更新 `pilot-core/src/main/resources/prompts/README.md`，清除已废弃的 `dispatch_agents` / `system/tools-dispatch.md` 过时引用，补齐全部 25 个目录职责，并注明 `system/{today,memory,project-rules,plan-context,plan-done}` 按需渲染与 `plan/continue.md` 预留用途。
   - 扩展 `PromptLibraryTest.allClasspathPromptTemplatesLoadAndRenderCleanly()`，递归遍历全部 156 份模板校验加载、frontmatter、无孤立 `{{`/`}}` 及样例渲染零残留。
   - 新增 `PromptSingleSourceArchitectureTest`，扫描 `pilot-core` 与 `pilot-server` 生产源码拦截硬编码提示词文本块、静态提示词常量及 `Message.system(...)` 内联长字面量，并内置正反例自测。

**最终全仓实测验收结果（macOS ARM64 JDK 25.0.5 + 实机原生库 + 真实 Chromium）**

- **三模块完整 Maven 测试**（`mvn test -pl pilot-kit,pilot-core,pilot-server -DskipFrontend=true`）：
  - `pilot-kit`：**30 run, 0 failures, 0 errors, 0 skipped**
  - `pilot-core`：**2,686 run, 0 failures, 0 errors, 18 skipped**（含 `PromptLibraryTest` **22/22**、`GuardianApprovalReviewerTest` 6/6、`LoopPromptCatalogTest` 2/2、`TextToolCallProtocolTest` 6/6）
  - `pilot-server`：**2,143 run, 0 failures, 0 errors, 7 skipped**（含 `PromptSingleSourceArchitectureTest` **2/2**、`PackageDependencyTest` **13/13**、`RegexSafetyArchitectureTest` **2/2**、`SchemaContractRoundTripTest` **2/2**、`RealChromiumJourneyE2eTest` **2/2**、`NativeAgentEquivalenceTest` **2/2**、`YamlStoreSecurityTest` **2/2**、`PortConflictResolverTest` **4/4**）
  - **三模块合计：4,859 run, 0 failures, 0 errors, 25 OS/opt-in 基线跳过**
- **前后端协议单源校验**：`node scripts/gen-schema.mjs --check` **7/7 同步通过**
- **全仓控制流嵌套扫描**：`scan_nesting.py` **1,440/1,440 文件，0 命中**（深嵌套 0 块 / 正向大块 `if` 0 块）
- **全仓中文注释与红线验收**：`check_comments.py` **1,440/1,440 文件，0 硬红线错 / 0 软警 / 0 裸奔长方法 / 全仓 `<= 500L`**（最长 `ServiceHarness.java` 500L）
- **跨平台验证范围**：已在 macOS ARM64 JDK 25.0.5 实机完成全量单测、原生库与真实 Chromium 回归，Linux `ss -ltnp` 降级与 Windows 路径分隔符均通过跨平台单元测试模拟覆盖，尚未在 Windows / Linux 实体机重跑。

---

## 四、续跑必备约束与环境速查

### 1. `aero-mq` 目标代码风格红线
- **Lombok 克制**：只用 `@Getter` / `@Setter` / `@Slf4j`（仅值对象/Map Key 才加 `@EqualsAndHashCode`）；禁止 `@RequiredArgsConstructor`、`@Data`、Lombok `@Value`、`@Builder`、`@NoArgsConstructor`/`@AllArgsConstructor`/`@ToString` 堆叠；写显式构造器并用 `Checks.isNotNull` + 中文提示（如 `"xxx 不能为空"`），Jackson 反序列化需要无参构造器时显式写 `public Foo() {}`。
- **校验与日志**：全仓用 `com.pilot.kit.util.Checks` 替代 `Objects.requireNonNull`（仅当既有测试明确断言 `NullPointerException` 时使用 `Checks.isNotNull(val, () -> new NullPointerException(...))`）；日志统一 `@Slf4j`。
- **注释与格式**：零 Clean Code 模板头、零大横线分割、零敷衍 Javadoc；用自然空行 + 大白话中文步骤注释 + 简洁字段行尾注释。
- **修饰符与导包**：普通可实例化类去掉多余 `final`（仅纯静态工具类和 `sealed` 子类保留 `final`）；零裸写全限定包名、零通配符导包。
- **三层 `record` 保护规则**：
  1. **Tier 1A/1B 硬保护**：`config/schema-types.json` 中的记录及 `BoundTool` 的 `Args` 记录原封不动留在原 `.java` 文件内；
  2. **跨包 / HTTP 公共 DTO**：保持对外兼容；
  3. **内部 / 私有 / 同包辅助 `record`**：全部转为 `@Getter`/`@Setter` POJO。
- **OpenAPI 抽取红线（`scripts/gen-schema-sdks.mjs`）**：严禁修改任何 `@RestController` 类名、`@*Mapping` 方法名、路径或 HTTP 动词；`@*Mapping(...)` 与方法签名之间不得插入超过 220 字符的注释或注解。

### 2. 编译测试环境与常用命令（Windows PowerShell 5.1）
- 必须切换 **JDK 25**（系统默认 JDK 21 会编译失败）：
  ```powershell
  $env:JAVA_HOME = 'D:\DevTools\jdks\corretto-25.0.5'
  $env:Path = "$env:JAVA_HOME\bin;$env:Path"
  ```
- PowerShell 5.1 禁止用 `&&` / `||`，含逗号的 Maven 参数必须加双引号，Surefire 3.5.6 包通配必须用斜杠 + `*Test`：
  ```powershell
  mvn test-compile -pl "pilot-kit,pilot-core,pilot-server" -DskipFrontend=true
  mvn test -pl pilot-server -DskipFrontend=true "-Dpilot.windows.sandbox.autodiscover=false" "-Dtest=com/pilot/server/interaction/*Test,PackageDependencyTest,RegexSafetyArchitectureTest,SchemaContractRoundTripTest"
  node scripts/gen-schema.mjs --check
  ```
- **Windows 已知非回归测试说明**：
  - `@WindowsJdkLoopbackSensitive` 标注的回环 HTTP 测试在 Windows JDK 25 上会自动跳过；
  - 本机未编译 `pilot_core_native.dll` 时 `CommandSecurityRedTeamTest.astRedTeam03/04/07/10/13` 属基线既有跳过/失败项；
  - Git 提交与推送规范：中文标题与正文，只推送 `master`，不创建或推送 `codex/*` / `swarm-*` 临时分支。
