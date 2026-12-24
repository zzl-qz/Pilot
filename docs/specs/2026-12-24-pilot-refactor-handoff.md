# Pilot 全仓分层风格重构（断网交接与续跑计划）

> 状态：进行中（已完成 `pilot-kit`、`pilot-core` 全部，以及 `pilot-server` Wave 3A–3O；仅剩 Wave 3P、Wave 3Q 与最终全仓验收） ｜ 更新时间：2026-12-24 08:49+08:00

## 一、一句话进展总览

本轮已按自底向上的分层路线与 `E:\aero-mq` 真实风格基准，完成了全仓绝大部分 Java 后端重构，并全部通过 JDK 25 编译、单元测试、架构守卫与协议一致校验，合入本地 `master` 并推送至 Gitee（`origin/master`）：

- **第一阶段 `pilot-kit`**：**100% 完成**（41 类，9 个包；已同步精简 `pom.xml` 与 `.github/workflows/ci.yml` 多余门禁，参见 [2026-12-23-kit-refactor.md](./2026-12-23-kit-refactor.md)）。
- **第二阶段 `pilot-core`**：**100% 完成**（Wave 2A–2M，54/54 个包，22/22 个千行大类全部拆解，阶段收口 775 个主文件风格债全清零，最大文件 497 行）。
- **第三阶段 `pilot-server`**：**15/17 波次完成**（Wave 3A–3O 全部落地，含 `SqliteStore`、`BrowserRuntime`、`BrowserControlService`、`RunSnapshotService`、`ChangeService`、`GitWorktrees`、`SubagentService`、`SessionController` 等大类拆解）。
- **剩余工作量（仅占全仓很小一部分）**：
  1. **Wave 3P**：4 个小包，共 **8 个主源码文件**（约 1,213 行）；
  2. **Wave 3Q（顶层压轴）**：`com.pilot.server.agent` 单包，**37 个主源码文件**（含最后 **4 个千行大类**：`AgentRunService`、`GoalExecutionPolicy`、`AgentRunPreparation`、`PreFlightLocator`）；
  3. **最终全仓三模块验收与风格债清零审计**。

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

---

## 三、公司续跑待办清单（从 `master` 最新节点直接接着干）

拉取最新 `master` 后，严格按下面 3 步推进，每步单独跑通门禁再提交推送：

### 步骤 1：Wave 3P（L18–L19 非 `agent` 收尾，4 包 8 个文件，~1,213 行）

可拆为 2 个互不重叠的切片并行推进：

- [ ] **切片 3P-1：`com.pilot.server.interaction`（2 个文件 + `package-info.java`）**
  - 目录：`pilot-server/src/main/java/com/pilot/server/interaction/`
  - 文件：`InteractionHub.java`（478L，建议适度拆出协助类保持清爽）、`InteractionController.java`（33L）、`package-info.java`（保留）
  - 契约保护：保留 `InteractionController` 类名与全部 `@*Mapping` 方法名/路径/动词
  - 验收测试：`com/pilot/server/interaction/*Test` + 三大守卫 + `gen-schema --check`

- [ ] **切片 3P-2：`project` -> `mobile`（根包）+ `workbench`（6 个文件 + 3 个 `package-info.java`）**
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

- [ ] **切片 3Q-1：`AgentRunService` 千行大类专班（8 文件 + `package-info.java`）**
  - 文件清单：
    - **`AgentRunService.java`（2,528L，历史全仓裸写全限定名最多热点 ~121 处，按执行/流式/收尾阶段拆成多个 <= 450L 协作类，全部裸写全限定名改标准 `import`）**
    - `RunExtensions.java`（233L）、`SessionQueue.java`（202L）、`RunUsageAccumulator.java`（83L）、`RunHandle.java`（81L）、`BudgetProgress.java`（33L）、`QueuedMessageCodec.java`（31L）、`ExecutionRunContext.java`（16L）、`package-info.java`
  - 新建协作类命名隔离前缀：`AgentRunService*` / `SessionQueue*`
  - 验收测试：`AgentRunServiceTest,AgentRunTaskControlTest,BackgroundCommandRunTest,NotificationHooksIntegrationTest,QueuedMessageCodecTest,RequestTotalsIntegrationTest,ServerCodingWorkflowIntegrationTest,SessionQueueTest,Wave1AgentLoopUpgradeTest` + 三大守卫 + `gen-schema --check`

- [ ] **切片 3Q-2：`GoalExecutionPolicy` 千行大类专班（10 文件）**
  - 文件清单：
    - **`GoalExecutionPolicy.java`（2,458L，拆解目标门控、证据校验与验证路由，消除 25+ 裸写全限定名与 `Objects.requireNonNull`/`LoggerFactory`）**
    - `GoalEvidence.java`（585L）、`InvestigationTracker.java`（554L）、`E2eRuntimeAdapters.java`（544L）—— 均需拆至 < 500L
    - `GoalE2eEvidence.java`（421L）、`AutoContinuePolicy.java`（364L，**注意内部含 `sealed` 密封继承层级，允许子类必须保留 `final` 或 `non-sealed`**）、`GreenCheckpointManager.java`（359L）、`RunArtifactValidationTracker.java`（324L）、`E2eReportController.java`（206L，保留全部 `@*Mapping` OpenAPI 签名）、`RunValidationRecorder.java`（164L）
  - 新建协作类命名隔离前缀：`GoalExecution*` / `GoalEvidence*` / `InvestigationTracker*` / `E2eRuntime*`
  - 验收测试：`ArtifactVerificationRunTest,AutoContinuePolicyTest,E2eReportControllerTest,FullStackE2eAutonomyIntegrationTest,GoalEvidenceTest,GoalExecutionPolicyTest,GoalModelEvaluationTest,GreenCheckpointManagerTest,HeterogeneousReviewRoutingTest,InvestigationDisciplineVerificationTest,InvestigationTrackerTest,RunValidationRecorderTest` + 三大守卫 + `gen-schema --check`

- [ ] **切片 3Q-3：`AgentRunPreparation` 千行大类专班（10 文件）**
  - 文件清单：
    - **`AgentRunPreparation.java`（1,963L，拆解上下文、工具与提示词准备阶段，每文件 < 500L）**
    - `SessionContextMaintenance.java`（375L）、`ContextMentionResolver.java`（363L）、`CompactionStateCollector.java`（204L）、`ProjectRuleLoader.java`（197L）、`AgentProfilesController.java`（159L）、`AgentProfileService.java`（64L）、`PreparedRunContext.java`（24L）、`DeferredToolRegistry.java`（25L）、`SessionPrefixSnapshot.java`（12L）
  - **硬保护 Tier-1A `config/schema-types.json` 记录（必须原封不动留在 `AgentProfilesController.java` 内）**：`ProfilePayload`、`ProfilesResponse`；同时保留 `AgentProfilesController` 全部 `@*Mapping` OpenAPI 签名
  - 新建协作类命名隔离前缀：`AgentRunPrep*` / `ContextMention*` / `SessionContext*`
  - 验收测试：`AgentProfilesApiTest,AgentRunPreparationTest,CompactionStateCollectorTest,DeferredToolRegistryTest,LaunchOptionsTest,ProjectRuleLoaderTest,ProjectRuleScopeTest` + 三大守卫 + `gen-schema --check`

- [ ] **切片 3Q-4：`PreFlightLocator` 千行大类与仓库定位专班（9 文件）**
  - 文件清单：
    - **`PreFlightLocator.java`（1,839L，拆解定位启发式规则，将内部私有 `record` 转为 `@Getter` POJO，消除 `LoggerFactory`）**
    - `ChineseDomainAnchors.java`（588L）、`RepositoryContext.java`（588L）、`MonorepoWorkspaceScanner.java`（587L）—— 均需拆至 < 500L
    - `CargoProjectHint.java`（135L）、`SearchHistoryTool.java`（102L）、`RepositoryBriefCache.java`（69L）、`WorkspaceOverviewTool.java`（65L）、`ReadTaskHistoryTool.java`（53L）
  - **硬保护 Tier-1B `BoundTool` 反射契约记录（原样保留 `record`）**：`ReadTaskHistoryTool.Args`、`SearchHistoryTool.Args`
  - 新建协作类命名隔离前缀：`PreFlight*` / `ChineseDomain*` / `RepositoryContext*` / `MonorepoWorkspace*`
  - 验收测试：`CargoProjectHintTest,ChineseDomainAnchorsTest,NativeAgentEquivalenceTest,PreFlightLocatorTest,ReadTaskHistoryToolTest,RepositoryBriefCacheTest,RepositoryContextTest,WorkspaceOverviewToolTest` + 三大守卫 + `gen-schema --check`

---

### 步骤 3：最终全仓三模块验收与风格债清零审计

- [ ] 全量三模块编译与测试（`pilot-kit`、`pilot-core`、`pilot-server`，确认零新增回归；Windows 下如本地存在 `.pilot/bin/pilot-sandbox.exe`，全量跑传 `-Dpilot.windows.sandbox.autodiscover=false`，并额外不带该参数单独复测 `OsSandboxTest`）
- [ ] 三大架构/契约守卫全绿：`PackageDependencyTest`（13/13）、`RegexSafetyArchitectureTest`（2/2）、`SchemaContractRoundTripTest`（2/2）
- [ ] 前后端协议单源校验全绿：`node scripts/gen-schema.mjs --check`（7/7 同步）
- [ ] 全仓三模块主源码风格债扫描清零：
  - `>= 1,000` 行大类数 = **0**（全仓 33 个千行大类全部拆完），主文件控制在 `<= 500` 行
  - `Objects.requireNonNull` = **0**
  - `LoggerFactory.getLogger` / `System.getLogger` = **0**（仅 `pilot-core` 纯 JDK JEP 458 引导类除外）
  - `// 已遵守 Clean Code 规范版本：v1.0` 机械头 = **0**
  - `// ====` / `// ----` 大横线 = **0**
  - `@RequiredArgsConstructor` / `@Data` / `@Value`(Lombok) / `@Builder` = **0**
  - 通配符导包 `import ...*;` = **0**
  - 行内裸写全限定类名 = **0**（除 `pilot-core` `CanonicalJson` 1 处同名类桥接）
- [ ] 将本文档状态更新为 `已验收` 并勾选全部待办项，中文提交并推送 `master` 至 `origin`（Gitee）与 `github`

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
