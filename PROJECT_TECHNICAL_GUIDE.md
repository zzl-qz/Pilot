# Pilot 项目模块与技术导览

更新日期：2026-12-15（代码基线 `7b6b7ab2`）。配套阅读：[架构与重构决策记录（ADR）](ARCHITECTURE_DECISIONS.md)、[公开用户与集成文档](docs-public/README.md)、[中文公开文档](docs-public/zh-CN/README.md)（本地工作区另含 gitignore 隔离的 24 篇机制规范索引 `docs/README.md`）。

本指南面向第一次接触 Coding Agent 的开发者，解释 Pilot 的模块和技术分别解决什么问题，以及它们如何组成一条完整的任务执行链。先理解任务如何运行，再沿源码入口深入，比从目录和类名逐个阅读更容易建立整体认识。

Pilot 把用户需求交给大模型分析，再由本地程序检查权限、读取代码、修改文件、执行命令或操作受控浏览器，并将结果送回模型。大模型提供下一步建议，Pilot 负责把建议变成受控操作、保存状态和向用户展示可复核的证据。两者共同构成任务执行与编码代理。

文中明确区分“已实现”“已有机制但存在缺口”“未覆盖或待实机验证的范围”，避免把规划或单平台测试当成全平台能力承诺。

## 1 先建立整体认识

### 从聊天模型到编码代理

用户提出“修复登录错误提示，并补测试”时，单次模型回答可以给出代码建议。要真正完成开发工作，还需要程序读取实际项目、让模型基于源码提出工具调用、执行修改、检查测试结果，并决定继续还是结束。

这些额外机制形成了 Agent 的运行环境，也常被称为 harness。Pilot 自己实现了这层运行环境，核心循环没有依赖 Spring AI 或 LangChain 之类的代理框架。

| 概念 | 在 Pilot 中的含义 | 为什么需要区分 |
| --- | --- | --- |
| 模型 Model | 通过 HTTP 调用的外部模型服务，返回文字或工具调用 | 模型服务不会因为收到一句“修改文件”就自动获得本地文件访问能力 |
| 智能体 Agent | 模型、上下文、工具、权限和执行循环的组合 | 它能够根据工具结果持续推进任务 |
| 工具 Tool | 一项后端明确注册的能力，例如读文件或运行命令 | 让模型意图转成可以检查、执行和记录的操作 |
| 项目 Project | 用户在界面中管理的项目记录，可以绑定多个文件夹 | 项目归属与磁盘位置不是同一个字段 |
| 工作区 Workspace | 本次工具操作对应的磁盘根目录 | 文件路径必须按本次会话的工作区解释 |
| 会话 Session | 一个项目中的长期对话，拥有历史和模型记忆 | 一段会话可以跨多次执行，不等于一个运行中的线程 |
| 运行 Run | 一次启动或续跑的执行实例，具有 runId 和结束状态 | 取消、耗时、错误和运行快照需要归属到具体一次执行 |
| 任务目标 Task | 原始目标、约束、验收要求和纠正记录 | 模型记忆被压缩或暂停后，任务要求仍要保留 |
| 计划 Plan | 执行任务时维护的步骤及其完成状态 | 计划可以调整，原始目标不能被计划悄悄替换 |
| 命令任务 Command Task | 一次实际启动的命令和进程，具有 taskId、日志及退出码 | 后台进程可能在模型结束本轮回答后仍继续运行 |

多智能体中还有子代理记录（`SubagentRecord` / `AgentProfile`），它表示由 `SubagentService` 派发给独立子 Agent 的子任务与角色配置。它与上表的会话级任务目标属于不同层次，不能混用状态。

### 建议阅读顺序

第一次阅读先看第 2 节的完整流程、第 3 节的模块地图，以及第 4 节的技术选择。随后按兴趣阅读执行、权限、长任务和多智能体。第 14 节提供按问题定位源码的路线。

## 2 从一次任务看整个系统

以“修复登录错误提示，补测试，保持 API 兼容”为例。下面是系统的一条可能执行路径，具体读取哪些文件、调用哪些工具由模型决定。

```mermaid
sequenceDiagram
    participant U as 用户与网页
    participant S as pilot-server
    participant L as AgentLoop
    participant M as 模型服务
    participant T as 工具执行与权限
    participant W as 工作区与命令进程
    U->>S: 提交目标、约束和验收条件
    S->>S: 占用运行槽位，保存任务与运行记录
    S->>L: 装配上下文、工具、权限和事件出口
    L->>M: 发送消息及可用工具定义
    M-->>L: 请求读取登录代码
    L->>T: 执行工具调用
    T->>W: 校验路径后读取文件
    W-->>L: 返回真实代码
    L->>M: 回填工具结果
    M-->>L: 请求修改文件及运行测试
    L->>T: 权限检查，需要时等待审批
    T->>W: 保存快照、修改文件、执行命令
    W-->>L: 返回修改结果、日志和退出码
    L->>M: 基于结果继续判断
    M-->>L: 返回总结
    L->>L: 核对计划及收尾检查
    L-->>S: 记录本轮结束及未完成事项
    S-->>U: 通过事件流展示结果与待验收状态
```

| 步骤 | 发生了什么 | 解决的问题 | 主要参与者 |
| --- | --- | --- | --- |
| 1 | 页面提交内容和任务要求 | 把自然语言输入与结构化约束一起交给后端 | 前端 `store/input.ts`、`SessionController` |
| 2 | 判断当前会话是否正在运行 | 连续点击发送时，避免并发启动两次执行 | `RunRegistry`、`AgentRunService` |
| 3 | 保存目标、准备历史、加载项目规则和工具 | 模型需要知道真实任务、可用能力和项目约定 | `TaskControlService`、`PromptLibrary`、`WorkspaceToolFactory` |
| 4 | 将消息及工具定义发送到模型 | 让模型选择下一步，而不是在 Java 中写死整个业务流程 | `AgentLoop`、`ModelClient` |
| 5 | 校验并执行工具，必要时等用户审批 | 防止模型给出的操作未经授权直接执行 | `ToolExecutor`、`PermissionGate`、`ApprovalBroker` |
| 6 | 将工具结果作为消息返回模型 | 让下一步基于实际源码、错误或测试结果 | `Message.tool`、`AgentLoop` |
| 7 | 持续修改和验证 | 一次模型调用通常不足以完成开发任务 | `AgentLoop`、文件工具、命令工具 |
| 8 | 保存事件、记忆、快照和日志 | 页面重连、续跑和排查问题需要这些记录 | 会话仓储、快照服务、命令任务管理器 |
| 9 | 模型尝试结束时检查计划和验证记录 | 减少过早交差和只描述方案却没执行的情况 | `CompletionGate`、计划仓储 |
| 10 | 有明确验收条件时等待用户核对 | 模型本轮结束与用户认可完成需要分别表达 | `TaskControlService`、任务卡 |

如果测试失败，工具结果会回传给模型，模型可以继续修复；如果权限被拒绝，也会返回拒绝原因。如果发生模型服务错误、取消或达到步数上限，运行会以相应状态结束并保留可用记录。

入口源码：[SessionController](pilot-server/src/main/java/com/pilot/server/session/SessionController.java)、[AgentRunService](pilot-server/src/main/java/com/pilot/server/agent/AgentRunService.java)、[AgentLoop](pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java)。

## 3 物理模块和功能模块

### 四个 Maven 模块与配套端工程

```mermaid
flowchart TD
    UI["pilot-web (React 19 静态网页)"] -->|"HTTP / 聚合快照 / SSE"| SERVER["pilot-server (Spring Boot 4.0.9)"]
    DESKTOP["pilot-desktop (Electron 45.2.1)"] -->|"HTTP / SSE"| SERVER
    MOBILE["pilot-mobile (Android + iroh Bridge)"] -->|"受限 API + 回执"| SERVER
    SERVER --> CORE["pilot-core (代理执行机制)"]
    SERVER --> KIT["pilot-kit (共享契约)"]
    CORE --> KIT
    SERVER --> STORE["SQLite WAL 与 .pilot/ 本地数据目录"]
    CORE --> MODEL["模型服务 (OpenAI / Anthropic / Gemini)"]
    CORE --> TOOLS["文件、代码图谱、命令、浏览器与 MCP 工具"]
    TOOLS --> LOCAL["工作区、OS 沙箱与外部进程"]
```

| 模块 / 工程 | 负责什么 | 为什么分开 | 当前实现方式 |
| :--- | :--- | :--- | :--- |
| `pilot-kit` | 插件宿主（`PluginHost`）、模型传输适配（`WireClient` / Gemini）、Schema 生成（`SchemaGen`）、类型化工具绑定（`ArgsBinder`）、JSON-RPC 信封 | 被 core 与 server 同时使用的契约放在最底层，避免两边各写一份 | Maven 纯 Java 25；仅依赖 Jackson、SLF4J |
| `pilot-core` | 执行循环、消息和模型协议、双层代码图谱（`CodeIndex`/`CodeGraph`）、行锚定编辑事务（`EditTransaction`）、结构化账本（`RunLedger`）、研发流守卫（`WorkflowGuard`）、验证适配器（`VerifyAdapter`）、工具、权限、压缩、MCP 与蜂群/协同契约 | 核心行为可以脱离 Web 服务独立测试和复用 | Maven 纯 Java 25；不依赖 Spring |
| `pilot-server` | 按领域包组织的 REST/SSE 接口（`com.pilot.server.<domain>.*`）、对象装配、会话调度、SQLite 持久化、浏览器运行时（Playwright/CDP/Ego Lite）、子代理、定时任务、安全与维护 | 把核心机制接入实际应用和操作环境 | Spring Boot 4.0.9、Spring Web MVC、JDBC、SQLite (`sqlite-jdbc` 3.50.3.0)、`pty4j` 0.14.0 |
| `pilot-web` | 项目导航、聊天、侧边栏状态、进度、审批、变更、内置 IDE、任务和命令面板 | 用户需要看见执行过程并随时介入 | React 19.3.1、TypeScript 6、Vite 6、Zustand 5、CodeMirror 6、StyleX |
| `pilot-desktop` | 跨平台桌面窗、托盘告警、原生目录选择、剪贴板文件桥接与端点安全守卫 | 复用 Web 工作台同时提供浏览器受限的原生能力 | Electron 45.2.1（Node ESM + Preload 隔离） |
| `pilot-mobile` | Android 端随时查看进度与审批（`:app` / `:transport` / `:bridge`） | 离开工位时通过免公网部署通道安全接管审批 | Gradle 8.11.1、Kotlin 2.2.21、JDK 21、`iroh` 1.1.0 |
| `schema/`、`sdk/`、`examples/` | OpenAPI / 事件 Schema、生成的 TS/Python SDK 与插件示例（`hello-py`、`hello-ts`） | 保持服务端协议与外部扩展/客户端单源一致 | `node scripts/gen-schema.mjs` 生成与校验 |

模块边界与最终发布方式需要分别理解。`pilot-web` 的前端源码位于 `pilot-web/frontend/`，构建产物落入 `pilot-web/src/main/resources/static` 并由 `pilot-server` 收入服务端包，所以普通启动只需要一个服务端进程，浏览器访问 `http://127.0.0.1:9999` 即可使用；开发期可通过 `npm --prefix pilot-web/frontend run dev:ui`（端口 `5173` 代理 `/api` 到 `9999`）调试界面。

### 包的职责与依赖方向

包按「一个变化原因」划分，不按技术层机械切分；每个含源码的包都必须有 `package-info.java` 一句话说明职责。

| 范围 | 分层（箭头指向被依赖方） |
| --- | --- |
| 会话 | `session.model`（领域数据，叶子）← `session.repository`（存储端口）← `session.repository.memory`（内存适配）← `session`（服务与事件流） |
| 工具 | `tool`（契约）← `tool.runtime`（调用账本、读守卫、提问代理）← `tool.agent` / `tool.search` / `tool.plugin` / 文件、命令、代码、Office 等具体工具 |
| 模块 | `pilot-kit` ← `pilot-core` ← `pilot-server`，反向依赖禁止 |

这三类约束由 `PackageDependencyTest` 机器校验：包级无环、包章程齐全、子包只允许向下依赖。新增包时三件事必须一起做——写 `package-info`、确认依赖方向、跑该测试。

这些拆分背后的取舍见 [结构重构决策记录](ARCHITECTURE_DECISIONS.md)。

### 按业务问题看功能模块

| 功能模块 | 它在解决什么问题 | 当前主要机制 | 重要边界 |
| --- | --- | --- | --- |
| 项目与会话 | 多个仓库和聊天如何归档、定位和继续 | Project、Session、仓储和工作区绑定 | 不会为每个会话自动创建独立 Git 工作区 |
| 执行调度 | 谁正在跑，什么时候启动下一件事 | RunRegistry、运行线程池、排队消息 | 当前运行索引在进程内，不是分布式调度 |
| Agent 主循环 | 模型如何根据工具反馈反复推进 | AgentLoop、多步消息、停止条件 | 模型能力仍决定任务质量 |
| 模型接入 | 如何切换兼容的模型服务 | ModelClient、HTTP、JSON、配置代理 | 协议兼容不保证各模型行为完全一致 |
| 提示词和项目规则 | 模型应该按什么方式工作 | Markdown 模板、仓库概览和根目录约定 | 提示词不能代替后端权限检查 |
| 工具执行 | 自然语言建议如何变成实际动作 | 工具注册表、参数、执行器、结果回填 | 只有注册并实现的能力可执行 |
| 权限和审批 | 哪些动作允许直接做，哪些要问用户 | 权限档位、工具属性、审批 Future | 不是系统级进程沙箱 |
| 文件和路径 | 模型如何找到并准确修改代码 | PathValidator、按片段读取、唯一匹配替换 | 命令进程内部读写不经过这些文件工具 |
| 命令管理 | 长测试和开发服务如何持续运行 | CommandTaskManager、状态、日志、进程树管理 | 不等于对进程访问范围的安全隔离 |
| 长任务控制 | 如何排队、纠正、暂停和保留目标 | 持久队列、纠正输入、任务卡与计划 | 暂停不会回滚已经产生的副作用 |
| 上下文管理 | 会话变长后如何继续向模型提供信息 | 裁减工具输出、摘要、预算和记忆持久化 | 摘要会损失细节，重要代码需要复读 |
| 事件与界面 | 用户如何实时知道发生了什么 | 事件信封、SSE、游标回放与前端去重 | 事件流断线不代表后端任务停止 |
| 变更与检查点 | 如何查看修改并有条件回退 | Git diff、写前快照、内容指纹、对话检查点 | 不覆盖所有命令和其他进程的文件副作用 |
| 多子智能体与协同 | 如何分担独立调研、并行写隔离与蜂群/团队协作 | `SubagentService`、Git Worktree 隔离合并、`SwarmBoardService`、跨会话协同 `SessionCoordinationService` | 非 Git 工作区回退至 `AgentScope` 路径约束 |
| 搜索和附件 | 如何给模型补充代码之外的信息 | 多源 `web_search`（API 优先 → 本地懒启动 SearXNG → 公开只读源）、`web_fetch`、文本/PDF/图片附件与语音转写 | 网页是外部不可信资料，图片理解依赖模型能力 |
| 观测与维护 | 如何判断失败原因及控制数据积累 | trace、指标、保留策略和启动恢复 | 指标有进程内范围，摘要日志不是完整回放 |

## 4 关键技术为什么出现在这里

| 技术 | 本项目用它解决的问题 | 在哪里出现 | 它不自动解决什么 |
| --- | --- | --- | --- |
| Java 与 JDK 25 | 实现代理执行、文件、网络和进程管理；后端编译和启动统一基线 | 根 `pom.xml`、启动脚本、Java 源码 | 不会因为使用 Java 就自动具备进程沙箱 |
| Maven Wrapper 3.10.0 与质量门禁 | 保持四模块依赖构建顺序与 Spotless 3.11.0 / Checkstyle 14.4.0 一致校验 | 根及各模块 `pom.xml`、`mvnw`、`mvnw.cmd`、`config/java/` | 不负责替模型验证其生成代码的业务正确性 |
| Spring Boot 4.0.9 与 Web MVC | 接收 API 请求、托管静态页面、装配服务对象和管理生命周期 | `pilot-server` | 不替代 AgentLoop 的执行策略 |
| JDK HttpClient | 连接模型服务、搜索服务和网页 | 模型客户端及 Web 工具 | 不提供业务级模型任务成功保证 |
| Jackson | Java 对象与 JSON 请求、响应、事件和本地记录之间转换 | 模型、仓储、配置和命令元数据 | JSON 格式合法不代表内容可信 |
| 工具定义和 JSON Schema | 告诉模型工具名字、参数与用途 | `Tool.parameters`、`ToolDefinition` | 不能代替工具内部的参数和权限验证 |
| SQLite 与 JDBC | 单机保存项目、会话、事件、消息、计划和配置 | `store` 包 | 本地数据库不能自动恢复已经失去所有权的系统进程 |
| WAL 与事务 | 缓解读写竞争，并一起保存有关联的数据库变更 | `SqliteStore`、JDBC 仓储 | 不能把数据库与磁盘上多个文件变成同一个原子事务 |
| SSE 与 EventSource | 后端向浏览器持续推送状态、文字、工具和审批事件 | SessionHistoryController、前端 `store/run-state.ts` | 浏览器断线恢复仍需事件存储、游标和去重 |
| 线程池与 CompletableFuture | HTTP 接口及时返回，后台执行任务，等待异步审批或子任务 | AgentRunService、ApprovalBroker、SubagentService | 并发不等于工作区隔离 |
| 虚拟线程 | 以较低线程管理开销处理命令输出和监控等待 | CommandTaskManager | 不限制子进程的文件、网络或 CPU 权限 |
| ProcessBuilder 与 ProcessHandle | 启动工具命令、读取输出、追踪和停止相关进程 | RunCommandTool、CommandTaskManager | 指定工作目录不能阻止进程访问其他目录 |
| Git 与 unified diff | 查看变更、管理分支与创建子代理独立 Worktree | ChangeService、SubagentCheckouts、BranchController | 普通会话不会因此自动拥有独立 checkout |
| SHA-256 内容指纹 | 判断准备回退的文件或已验证工作区是否被外部修改 | RunSnapshotService、ShadowGitSnapshotStore、WorkspaceFingerprint | 哈希比对不是进程隔离，也不能独自解决所有并发竞争 |
| JSONL 与 JSON 文件 | 追加工具摘要、保存命令元数据、任务要求、快照和审计副本 | `.pilot/` 下的不同目录 | 审计副本不代表已有完整恢复流程 |
| SearXNG 与 Python 虚拟环境 | 提供可配置的本地搜索服务，隔开它的 Python 依赖 | LocalSearchRuntime | 不负责隔离 Agent 启动的任意命令 |
| JUnit 与 Node 内置测试器 | 验证核心、接口和前端纯逻辑的确定性行为 | Java 与 JavaScript 测试目录 | 不能从组件测试数量推导真实模型成功率 |

版本以构建文件和运行时代码为准。Node 主要用于前端逻辑测试和被代理项目的工具链，Python 主要用于本地搜索等辅助能力；Pilot 的服务端仍是 Java 程序。

## 5 模型执行和工具调用如何配合

### AgentLoop 负责反复推进

**要解决的问题：**开发任务不是一次请求一次回答，模型需要读代码、见到结果后修改方案，再决定是否继续。

AgentLoop 每步整理消息并请求模型。模型可以返回文字，也可以提出一个或多个工具调用。工具调用经过 ToolExecutor 执行后，结果作为工具消息加入对话，下一步模型就能看到成功、失败、拒绝或测试输出。

循环还会处理取消、当前任务的纠正输入、重复工具调用、最大步数、未完成计划和收尾提醒。连续请求同样的工具及参数达到阈值时中断，防止无意义重复。模型失败按类别处理：断网、超时、连接中途断开、408、429、5xx 都一直重试，节奏约 3 秒一次，只有用户取消才停，避免一次抖动或一段服务端故障让任务判死；只有鉴权或权限不足、余额或额度耗尽、模型不支持、请求或响应结构非法这类重试也不会变好的错误才立刻失败并报告原因。

AgentLoop 负责“接下来还要不要继续”，不是“这些业务代码是否已经正确”的最终裁判。模型通过普通工具选择并执行验证，运行时记录真实结果；默认装配不会替模型自动执行隐藏的项目测试或据此否决交付。当前收尾门有提醒次数上限，不能把它当成不可绕过的发布验证门。

源码：[AgentLoop](pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java)、[ModelRetryPolicy](pilot-core/src/main/java/com/pilot/core/loop/ModelRetryPolicy.java)、[CompletionGate](pilot-core/src/main/java/com/pilot/core/loop/CompletionGate.java)。

### ModelClient 隔开执行逻辑和模型协议

**要解决的问题：**不能让主循环到处关心 HTTP 地址、JSON 字段和模型服务配置。

`ModelClient` 定义主循环需要的接口，当前提供 `OpenAiCompatibleModelClient`（Chat Completions）、`OpenAiResponsesModelClient`（Responses API）与 `AnthropicMessagesModelClient`（原生 SSE 流式解析与 Prompt Caching 断点），并由 `MeteredModelClient`、`ModelUsageParser` 与 `ModelPricing` 汇总 token 用量与费用。流式调用会拼接工具参数片段并将文字与推理预览向上交付。

`ModelClientProvider` 根据当前模型配置创建或复用实际客户端。用户在界面修改模型、端点、超时或计价后，后续请求使用新配置，不需要把整个主循环重写；没有模型密钥时可在模型设置中选择 Mock 模式体验界面流程（不代表真实模型能力测试）。

源码：[ModelClient](pilot-core/src/main/java/com/pilot/core/model/ModelClient.java)、[OpenAiCompatibleModelClient](pilot-core/src/main/java/com/pilot/core/model/OpenAiCompatibleModelClient.java)、[AnthropicMessagesModelClient](pilot-core/src/main/java/com/pilot/core/model/AnthropicMessagesModelClient.java)、[ModelClientProvider](pilot-server/src/main/java/com/pilot/server/model/ModelClientProvider.java)、[ModelSettings](pilot-server/src/main/java/com/pilot/server/model/ModelSettings.java)。

### PromptLibrary、项目规则、技能体系与长期记忆

**要解决的问题：**相同的工具能力，如果没有任务规则、可复用工作流技能和历史经验，模型仍可能做错方向。

系统提示由身份、流程、工具策略、浏览器/审查协议、多智能体与蜂群规则和输出要求等 Markdown 模板组成。运行时注入仓库快照（`pilot.agent.repository-brief` 可选 `full` / `brief` / `off`）、Git 状态、构建线索和项目约定：支持工作区根目录的 `AGENTS.md` 以及 `.pilot/rules` 目录下的标准 Glob 路径匹配规则（由 `ProjectRuleLoader` 归一化解析）。

技能体系按 `PROJECT > USER > BUILTIN` 三级扫描（当前内置 **25 个**技能含 `ego-browser`、`swarm`、`plan-interview`、`deep-boost`、`parallel-teamwork`、`lesson-learn`、`human-craft` 等），默认开启 `pilot.skills.discover-user-compat=true` 自动发现本机 `~/.agents/skills`、`~/.agent/skills`、`~/.claude/skills`、`~/.cursor/skills` 兼容目录（Pilot 自有目录优先，卸载绝不误删外部目录），并以三层渐进式披露保护上下文预算；前端支持无显式 `command` 的外部技能以 `/<name>` 回落进入 `/` 命令菜单（详见 [技能与项目规则指南](docs-public/zh-CN/skills-and-rules.md) 及本地机制文档 `docs/mechanisms/14-project-rules-skills.md`）。外置长期记忆由 `MemoryStore` 管理，正式索引 `MEMORY.md` 经预算裁剪后注入，`remember` 仅写入待审草稿、`read_memory` 按需检索，情景记忆召回挂接在当轮输入上下文中以避免击穿多轮 KV 前缀缓存。

提示词可通过 `PILOT_PROMPTS_DIR` 覆盖，减少调试时重新打包的成本。模板使用 `{{name}}` 变量，缺少变量就报错，避免把未渲染的提示词交给模型。

提示词和技能能告诉模型“不要越权”“先运行测试”。真正是否允许执行，还要由工具权限、高危命令红线和沙箱边界决定。

源码：[PromptLibrary](pilot-core/src/main/java/com/pilot/core/prompt/PromptLibrary.java)、[SkillCatalog](pilot-core/src/main/java/com/pilot/core/skill/SkillCatalog.java)、[SkillService](pilot-server/src/main/java/com/pilot/server/skill/SkillService.java)、[MemoryStore](pilot-core/src/main/java/com/pilot/core/memory/MemoryStore.java)、[提示词目录](pilot-core/src/main/resources/prompts)、[运行时提示装配](pilot-server/src/main/java/com/pilot/server/agent/AgentRunPreparation.java)。

### ToolRegistry 和 ToolExecutor 执行明确能力

**要解决的问题：**模型给出的工具名和参数，需要映射到具体代码，并统一经过权限、结果和事件处理。

ToolRegistry 是工具目录；ToolExecutor 是单次调用的执行流程。执行器先找工具，再判断允许、拒绝或需要审批；获批后还会在开始执行前检查暂停、取消和纠正信号。工具结果中的已修改路径及检查摘要会交给主循环，用于展示和收尾判断。

| 工具 | 解决的问题 | 结果或副作用 |
| --- | --- | --- |
| `list_dir`、`glob_files`、`search_text`、`read_file` | 查文件、按名字找文件、找调用、按范围读取源码；`read_file` 还能读图片，并对 PDF 抽取文本（扫描件渲染为图片） | 返回所见内容；图片以图片消息交给模型 |
| `edit_file`、`create_file`、`apply_patch`、`anchored_edit` | 精确替换、创建文件、跨文件补丁（支持裸 `@@` 乱序 hunk 自动重排）与 2 位行指纹锚定编辑（`EditTransaction` 跨文件原子落盘） | 主会话直接写工作区并留写前快照；写子代理按配置在独立 Git Worktree 中运行 |
| `read_symbol`、`impact_radius`、`code_symbol`、`code_diagnostics`、`lsp` | 基于双层代码图谱（`CodeIndex` / `CodeGraph`）与 `LspPool` 按符号精准读取、分析改动影响半径与增量诊断 | 只读放行，减少盲读整文件轮次 |
| `run_command` | 编译、测试、lint、启动服务或检查 Git；支持 `&& \|\| ; \|` 串联，每一段独立校验 | 查看类命令只读放行，构建与写入类按权限档位审批；启动真实进程并受 `OsSandbox` 约束 |
| `browser`、`browser_agent` | 统一 `BrowserBackend` 支持内置 Playwright Chromium、外部 CDP 以及可选本机 **Ego Lite (`ego-browser`)** 桥接引擎（`/ego-browser` 或 `ego-browser` 技能实现单轮定向路由而不改写全局设置，结束经 `releaseTurnControl` 释放控制保留结果页）；支持多层同源 `iframe`/Shadow DOM 穿透、Take Control 与 Stop 即时抢占及交互式录像回放 | `browser_agent` 禁用 `evaluate` 与文件/Shell 工具；双端强制主机黑白名单与 CDP 破坏性命令拦截，支付页自动交互硬拦截，宿主机证据自动写入 `BrowserEvidenceService` |
| `remember`、`read_memory` | 写入长期记忆待审草稿与按关键词/类型按需检索正式记忆 | 候选草稿隔离在 `drafts.json`，需用户审阅后发布至 `MEMORY.md` |
| `office` | 创建与检查 XLSX、PPTX、DOCX、PDF 及逐页渲染 | 工作区受控写路径，配合内置通用文件预览器检查 |
| `mcp_tools`、`mcp_call` | 按需发现并调用 `.mcp.json`（工作区 > 用户级 > 插件包）配置的 MCP **stdio 与 Streamable HTTP** 服务器工具 | 每次请求只带这两个定义；未信任服务器启动需审批，已信任服务器按配置哈希与工具哈希钉住，漂移退回审批；远程 HTTP 不跟随重定向且脱敏头信息。见 [MCP 信任模型](docs-public/design-mcp-trust.md) |
| `command_status`、`command_logs`、`stop_command` | 跟踪已经启动的长命令 | 查询状态、增量日志或发出终止请求 |
| `update_plan`、`use_skill` | 维护任务计划步骤与按需加载技能正文/参考文件 | 更新计划并发出事件；技能仅注入指引不突破权限边界 |
| `web_search`、`web_fetch` | 多源联网搜索（API 优先 → 本地懒启动 SearXNG → 公开只读源）和读取网页 | 发起受控网络请求，返回标记为不可信的外部资料 |
| `spawn_agent`、`wait_agents`、`send_agent_message`、`close_agent`、`merge_agent_worktree`、`swarm_board`、`coordinate_session` | 派生独立上下文子代理、Git Worktree 写隔离合并、蜂群消息板与跨会话协同 | 只读子代理裁剪写入与递归工具；写子代理按配置在独立 Worktree 或受限 `AgentScope` 运行 |

### 工具能力随运行时声明

`Tool.availability()` 让依赖外部进程的工具声明自己此刻能否使用：`ToolRegistry.definitions()` 与系统提示词只包含可用工具，调用不可用工具会得到带原因的错误，提示模型不要重试。浏览器要等 sidecar 握手并真的启动过一次浏览器才算可用，MCP 要工作区配置了服务器才可用。权限则可以按「这一次调用」判定（`Tool.readOnly(args)`、`LocalInteraction`），所以 `run_command` 里的 `git status` 与 `mvn test`、`browser` 里的快照与点击会得到不同的审批结果。工具产出的图片（截图、PDF 页面、MCP 图片）作为 `ToolResult.images` 返回，循环把它们放进紧随工具结果之后的一条用户图片消息，旧图片只保留最近几条。

工具参数定义帮助模型使用正确形状，后端仍必须校验输入。给模型看不到某个工具可以减少误用，但也应确认其他工具没有绕过相同边界的能力。

源码：[Tool](pilot-core/src/main/java/com/pilot/core/tool/Tool.java)、[ToolRegistry](pilot-core/src/main/java/com/pilot/core/tool/ToolRegistry.java)、[ToolExecutor](pilot-core/src/main/java/com/pilot/core/loop/ToolExecutor.java)、[WorkspaceToolFactory](pilot-server/src/main/java/com/pilot/server/tool/WorkspaceToolFactory.java)。

## 6 权限 文件边界和沙箱分别负责什么

### 权限门决定这一次工具能不能执行

**要解决的问题：**同样一次文件写入，有时用户允许自动执行，有时必须逐次确认。

| 权限模式 | 文件读取 | 文件写入 | 命令 |
| --- | --- | --- | --- |
| READ_ONLY | 放行只读工具 | 拒绝 | 拒绝 |
| ASK | 放行只读工具 | 等待审批（含改动 Diff 预览） | 等待审批 |
| AUTO_EDIT | 放行只读工具 | 实现 WritesFiles 的文件工具直接执行 | 等待审批 |
| AUTO（默认） | 已注册工具范围内放行 | 放行 | 常规放行；`CommandRiskGuard` 强制阻断删根/家/工作区目录，强推受保护分支与敏感凭证外发强制二次确认 |

消息级 `plan` 分析模式和 `/review` 只读审查模式会在 `AgentRunPreparation` 阶段直接剥离所有写入与副作用工具，并强制 `READ_ONLY` 权限门。判断以工具实际类型和 `readOnly()`/`confirm()` 属性为准，不能只看工具名字。只读 `spawn_agent` 子代理的工具表在构造时就被裁剪为父级只读工具，`READ_ONLY` 会话也可派只读探索；可写子代理与 `merge_agent_worktree` 按当前权限档位及 Git Worktree / `AgentScope` 边界受控执行。

审批请求通过 callId 登记，执行线程等待 CompletableFuture；界面批准或拒绝后完成该等待。超时按拒绝处理。审批当前在内存中，重启后不能把旧请求当成仍已获准。

源码：[PolicyPermissionGate](pilot-core/src/main/java/com/pilot/core/permission/PolicyPermissionGate.java)、[InMemoryApprovalBroker](pilot-core/src/main/java/com/pilot/core/approval/InMemoryApprovalBroker.java)、[ApprovalController](pilot-server/src/main/java/com/pilot/server/permission/ApprovalController.java)。

### PathValidator 决定文件工具可以解析哪个路径

**要解决的问题：**模型给出的 `../`、绝对路径或工作区中的符号链接可能指向其他目录。

PathValidator 把路径规范化，比较工作区真实路径，并检查目标或最近已存在的祖先，减少通过符号链接和新建路径越界的情况。绑定 AgentScope 后，还会按文件白名单过滤文件工具、目录和搜索视图。

编辑工具要求 old_string 唯一匹配，避免“把所有同名代码都替换掉”。主会话编辑前调用快照接口保存原文件，再写入工作区。

这些检查约束经过相应文件工具的操作。进程被启动后，它自己调用操作系统读写文件，并不会回调 PathValidator。因此“设置工作目录”和“检查命令名”都不能让子进程只看见那一个目录。

源码：[PathValidator](pilot-core/src/main/java/com/pilot/core/workspace/PathValidator.java)、[EditFileTool](pilot-core/src/main/java/com/pilot/core/tool/file/EditFileTool.java)、[AgentScope](pilot-core/src/main/java/com/pilot/core/workspace/AgentScope.java)。

### 当前的三种隔离不要混淆

| 隔离层次 | 具体作用 | 当前状态 |
| --- | --- | --- |
| 上下文独立 | 子 Agent 与浏览器子代理读过的大量内容不直接塞进父模型上下文 | 已实现（`spawn_agent`、`browser_agent`） |
| 独立工作树写隔离 | 写子代理在独立 Git Worktree 开展修改并经审校合回主分支 | 已实现（`SubagentCheckouts` / `GitWorktrees` / `MergeAgentWorktreeTool`）；非 Git 工作区回退受限 `AgentScope` |
| 系统进程隔离 | 操作系统限制命令实际能访问的文件、网络、凭据和资源 | macOS（Seatbelt）与 Linux（bubblewrap）已默认接入 `OsSandbox`（含 PTY 放行），容器后端覆盖校验命令；Windows 受限运行器需独立配置与实机验收 |

后续可以自研统一执行层，并接入 Windows 原生限制或容器等后端。容器是实现进程边界和固定环境的一种选择，不是 Agent 多轮执行、多任务并行和持久化的前提。第 13 节说明讨论中的方案。

## 7 长任务为什么需要多套生命周期

### 运行服务管理模型执行

**要解决的问题：**网页请求不能一直阻塞到开发任务完成，还要防止同一会话重复启动。

SessionController 接收请求，RunRegistry 占用会话运行槽，AgentRunService 把执行放到线程池并装配本轮工具和事件出口。普通消息在会话已有运行时进入队列，等当前任务满足结束条件后再独立启动。

RunRegistry 还协调回退和切换分支等工作区操作。它不保证多个不同会话自动使用独立文件树，也不属于跨进程的分布式锁。

源码：[AgentRunService](pilot-server/src/main/java/com/pilot/server/agent/AgentRunService.java)、[RunRegistry](pilot-server/src/main/java/com/pilot/server/run/RunRegistry.java)。

### Queue 和 Steer 区分下一件事与当前纠正

| 用户操作 | 例子 | 系统含义 |
| --- | --- | --- |
| 排队消息 | “修完登录后，再补注册页测试” | 当前任务结束后启动新的独立任务 |
| 立即纠正 | “当前只修改登录页，保持 API 不变” | 在接下来的安全步骤边界调整当前任务 |
| 暂停 | “先停一下，我检查一下” | 保留目标、计划、记忆及队列，停止继续推进 |
| 继续当前 | “按原任务接着做” | 使用保存的记忆与任务要求恢复执行 |

纠正请求绑定预期的 runId，避免用户按下按钮时任务已切到下一项而纠正了错误对象。审批期间发生纠正也要重新检查，不能拿着过期方案继续执行。

当前暂停主要在步骤边界生效，已开始的工具会先完成；后台命令有独立任务，应通过命令停止入口管理。暂停不会撤销已经写入的代码。

源码：[QueuedMessageRepository](pilot-server/src/main/java/com/pilot/server/store/QueuedMessageRepository.java)、[AgentLoop 控制信号](pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java)、[TaskControlController](pilot-server/src/main/java/com/pilot/server/run/TaskControlController.java)。

### 任务卡保存目标 计划记录过程 验收判断结果

**要解决的问题：**长期运行中，模型可能只记得最近一步，或者把“步骤勾完了”当成“用户需求满足了”。

TaskControlService 单独保存原始目标、约束、验收条件、证据和纠正记录。计划由 update_plan 工具更新，两者在续跑时共同提供给模型。纠正方向会取消已有验收勾选，保留旧证据供重新核对。

CompletionGate 会在改了代码却没有成功检查记录时催模型去验证，也会要求对照目标自审；这是有限次数的提醒。显式验收条件则要求用户勾选并提供证据，未通过时任务显示待验收并保留队列。

三种结束应分别判断：模型本轮不再调用工具、计划步骤全部完成、任务通过用户验收。任何一种都不能自动替代另外两种。

源码：[TaskControlService](pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java)、[UpdatePlanTool](pilot-core/src/main/java/com/pilot/core/tool/agent/UpdatePlanTool.java)、[CompletionGate](pilot-core/src/main/java/com/pilot/core/loop/CompletionGate.java)。

### CommandTaskManager 管理真实进程

**要解决的问题：**开发服务器不会主动退出，大型测试可能运行很久。模型应能先得到任务 ID，之后查询结果，而不是把“启动成功”误当“测试成功”。

主会话的 run_command 使用受托管命令构造器：前台命令等待结果，后台命令立即返回 taskId。状态、增量日志和停止分别通过 command_status、command_logs、stop_command 和页面命令面板提供。

管理器持久保存元数据和日志，监控进程及后代，提供并发、日志和保留数量限制。日志 offset 按 Unicode 码点计数，调用方应使用返回的 nextOffset，避免中文或表情导致漏读或重复。命令结束后还会等待输出读取，尽量保存最后一段日志。

RUNNING 和 STOPPING 不能算验证成功；检查摘要需要匹配实际任务的结束状态和退出码。取消、超时、输出超限等状态，即使恰好取得退出码 0，也不算成功验证。

恢复记录不代表恢复进程所有权。重启时，旧 RUNNING 或 STOPPING 命令会标记为 INTERRUPTED，不会按旧 PID 操作进程。当前基于 ProcessHandle 的追踪也无法可靠兜住所有已经脱离父进程的后台程序，这正是原生进程管理和隔离后端后续要加强的部分。

源码：[CommandTaskManager](pilot-core/src/main/java/com/pilot/core/tool/command/CommandTaskManager.java)、[RunCommandTool](pilot-core/src/main/java/com/pilot/core/tool/command/RunCommandTool.java)、[CommandToolSupport](pilot-core/src/main/java/com/pilot/core/tool/command/CommandToolSupport.java)、[CommandTaskController](pilot-server/src/main/java/com/pilot/server/tool/CommandTaskController.java)、[前端命令逻辑](pilot-web/frontend/src/lib/command-tasks.ts)、[命令面板](pilot-web/frontend/src/components/inspector/CommandsPanel.tsx)。

## 8 记忆 历史和本地存储各保存什么

### 模型记忆与界面历史分开保存

**要解决的问题：**用户要看完整过程，模型却不能每次都接收越来越长的完整历史。

界面历史由事件组成，包括运行开始、工具、审批、计划、失败和完成等。模型记忆由 system、user、assistant 和 tool 消息组成，是下一次请求真正送给模型的内容。两者分别持久化，压缩模型记忆不会自动删除已经保存的界面事件。

ContextBudget 在采样前检查预算，逐步减少旧工具输出、截短超长输出、请求模型生成交接摘要，并在过满时裁减最旧的消息组。token 是模型处理文本的单位；当前按字符估算而非使用具体模型的精确 tokenizer，所以预算是工程近似值。

摘要能减少消息体积，但可能丢细节。因此任务要求独立保存，重要源码应按需重新读取，不能因为摘要里说“测试通过”就替代实际验证证据。

源码：[ContextBudget](pilot-core/src/main/java/com/pilot/core/loop/ContextBudget.java)、[ContextCompactor](pilot-core/src/main/java/com/pilot/core/loop/ContextCompactor.java)、[ConversationRepository](pilot-core/src/main/java/com/pilot/core/session/repository/ConversationRepository.java)。

### SQLite 保存结构化应用记录

默认使用 `.pilot/pilot.db`，通过 JDBC 直接操作。项目、会话、事件、运行、模型和权限设置、模型消息、计划、排队消息分别有对应表或仓储。WAL 让读写并发更实用，busy_timeout 缓解短暂的写入竞争。

测试可以切换到内存仓储，不污染用户数据。存储接口与实现分开，也使核心执行机制不必知道 SQLite 的 SQL 细节。当前采用本地单机取向，没有引入 ORM 或外部数据库服务。

源码：[StoreConfiguration](pilot-server/src/main/java/com/pilot/server/store/StoreConfiguration.java)、[SqliteStore](pilot-server/src/main/java/com/pilot/server/store/SqliteStore.java)、[JDBC 仓储目录](pilot-server/src/main/java/com/pilot/server/store)。

### 本地文件补充保存大内容和运行材料

| 位置 | 主要保存什么 | 用途和边界 |
| --- | --- | --- |
| `.pilot/pilot.db` | 结构化会话、消息、事件、计划、配置等 | 读取历史和恢复应用状态 |
| `.pilot/snapshots/` | 写前文件和运行检查点材料 | 有条件撤销通过快照接口记录的修改 |
| `.pilot/traces/` | 工具参数、结果摘要和耗时等 JSONL | 排查执行过程；不是完整输出或完整模型调用回放 |
| `.pilot/commands/` | 命令 JSON 元数据与追加日志 | 查询长命令状态、结果和输出 |
| `.pilot/attachments/` | 持久化附件 | 避免把大段二进制直接塞入会话记录 |
| `.pilot/multi/` | 多智能体沙箱审计副本和临时验证材料 | 当前审计副本不等于沙箱重启自动恢复 |
| `.pilot/runtime/` | 可管理的 Python、Node 工具链 | 改善环境准备，不提供进程安全边界 |

会话级任务要求也由 TaskControlService 保存在数据目录的独立 JSON 中。具体子路径和覆盖项以配置及实现为准，修改 `PILOT_DATA_DIR` 会改变默认数据根目录。

数据目录可能包含代码、会话、命令输出、浏览器证据和模型凭据。`SecretScrubber` 对错误摘要、命令输出、请求诊断落盘及一键导出脱敏诊断包（`GET /api/diagnostics/export`）做全链路密钥脱敏；POSIX 文件系统上 `.pilot/pilot.db` 与请求落盘文件默认收紧为 `0600`（仅当前用户可读写），但 SQLite 内部仍非全库加密存储，不应随意公开或上传 `.pilot/` 目录。

## 9 事件流如何把后端过程还原到界面

**要解决的问题：**任务可能执行数分钟，用户不能只看到一个一直旋转的等待标志。

后端把过程转换为 SessionEvent，再包成 EventEnvelope。信封包含会话、runId、时间、类型、协议版本和会话内递增序号。SessionService 将事件持久保存并交给订阅者，浏览器使用 EventSource 接收 SSE。

SSE 是服务端向浏览器推送的通道；提交消息、批准工具和停止任务仍使用普通 HTTP API。重连时通过 after 或 Last-Event-ID 获取错过的事件，前端根据 sequence 去重。慢客户端不会无限拖住 Agent；订阅积压后可以断开，再从保存的历史补拉。

模型服务向 Pilot 的文字流与 Pilot 向浏览器的会话事件流属于两条链路。前者是模型协议，后者还要传工具、审批、计划和状态，不能简单转发模型原始数据代替。

界面是 React 19 + TypeScript 单页应用，入口 `pilot-web/frontend/src/main.tsx`；首屏通过 `GET /api/workbench/snapshot` 一次性聚合加载，切换会话通过 `GET /api/sessions/{id}/snapshot` 收敛元状态查询，实时事件经标准 `event:heartbeat` 保活的单一 SSE 通道增量同步；状态按领域拆分为 `src/store/*` 的 Zustand 切片，接口按领域拆分为 `src/api/*`，纯逻辑放在 `src/lib/`，组件在 `src/components/`（侧边栏 `Sidebar.tsx` 收敛为单行 Codex 风格旋转圆环、紧凑待处理胶囊与右侧常驻时间戳）。构建用 Vite（`pilot-web/frontend/package.json` 的 `build` 脚本），产物由 Maven 打进服务端静态资源，运行时只启动一个后端进程。开发期可用 `npm --prefix pilot-web/frontend run dev:ui`（5173 端口代理 `/api` 到 9999）起前端开发服务器。

源码：[EventEnvelope](pilot-core/src/main/java/com/pilot/core/event/EventEnvelope.java)、[SessionService](pilot-core/src/main/java/com/pilot/core/session/SessionService.java)、[事件类型](pilot-core/src/main/java/com/pilot/core/event/EventType.java)、[WorkbenchSnapshotController](pilot-server/src/main/java/com/pilot/server/workbench/WorkbenchSnapshotController.java)、[SessionSnapshotController](pilot-server/src/main/java/com/pilot/server/session/SessionSnapshotController.java)、[SessionHistoryController](pilot-server/src/main/java/com/pilot/server/session/history/SessionHistoryController.java)、[前端入口](pilot-web/frontend/src/main.tsx)、[状态与事件流](pilot-web/frontend/src/store/run-state.ts)、[前端事件处理](pilot-web/frontend/src/lib/workbench-sync.ts)。

## 10 变更 检查点和 Git 分支分别解决什么

| 能力 | 用户的问题 | 当前实现 | 范围 |
| --- | --- | --- | --- |
| 工作区 diff | “现在有哪些文件和行发生变化” | ChangeService 读取 Git 状态及 diff，补充未跟踪文件展示 | 同一工作区可能包含人工或其他会话的修改 |
| 运行 diff | “这一轮主要改了什么” | 使用运行记录和快照等关联具体改动 | 能力受已记录路径和快照范围限制 |
| 代码回退 | “撤销从某条消息开始的文件修改” | 写前快照、当前内容指纹、连续修改衔接校验 | 不覆盖所有命令和外部程序副作用 |
| 对话回退 | “恢复当时模型记忆和计划” | 运行开始前的对话检查点，配合事件裁剪 | 选择仅对话时文件保持当前状态 |
| 对话分支 | “从这里尝试另一种提问方式” | 新建同项目会话并复制所选位置之前的材料 | 分支会话仍共享当前工作区文件 |
| Git 分支 | “保留另一条代码演进路线” | BranchController 在当前仓库创建并切换分支 | 创建分支没有自动复制出另一个工作目录 |

RunSnapshotService 在文件写工具第一次修改某个路径前保存原内容。回退前核对文件是否又被用户改过，并检查快照可用性；冲突时阻止覆盖。单文件快照存在大小上限，链接文件等场景也有保护限制。

只撤代码、只撤对话和一起撤有不同后果。检查点解决本地操作恢复，Git 负责长期版本历史。未来独立子任务工作区和产物应用还需要另外的提交、验证与恢复协议。

源码：[RunSnapshotService](pilot-server/src/main/java/com/pilot/server/workspace/RunSnapshotService.java)、[ChangeService](pilot-server/src/main/java/com/pilot/server/workspace/ChangeService.java)、[CheckpointController](pilot-server/src/main/java/com/pilot/server/session/history/CheckpointController.java)、[BranchController](pilot-server/src/main/java/com/pilot/server/git/BranchController.java)。

## 11 多子智能体、蜂群与跨会话协同

### 统一子代理与三种协作形态

**要解决的问题：**跨目录调研容易把大量中间上下文塞满主对话；多项独立实施需要各自隔离的文件树；团队或蜂群模式还需要成员间直接沟通与防冲突协调。Pilot 已用统一 `SubagentService` + Git Worktree + `SwarmBoardService` + `SessionCoordinationService` 替代早期的内存 `DiffSandbox` / `MultiAgentService` 方案（详见 [ADR-109](ARCHITECTURE_DECISIONS.md#adr-109-子代理-git-worktree-写隔离蜂群消息板与跨会话协同) 及本地机制文档 `docs/mechanisms/07-multi-agent-dispatch.md`）。

| 协作入口 | 适用场景 | 当前实现方式 | 关键边界 |
| :--- | :--- | :--- | :--- |
| `spawn_agent` / `wait_agents` / `send_agent_message` / `close_agent` | 独立只读调研或并行子任务实施 | `SubagentService` 派生独立上下文 `AgentLoop`，支持自定义 `AgentProfile`、后台并发槽位控制与取消级联（含子代理登记命令的联动回收） | 只读子代理裁剪写入与递归工具；写子代理按配置在独立 Git Worktree 或受限 `AgentScope` 运行 |
| `merge_agent_worktree` | 将写子代理在独立 Worktree 的成果审校合回主工作区 | `SubagentCheckouts` / `GitWorktrees` 为写子代理分配独立工作树，完成后校验冲突再合并 | 依赖 Git 仓库环境；非 Git 目录回退路径白名单约束 |
| `swarm_board`（`/swarm`） | 多智能体共享消息板协作与并行攻坚 | `SwarmBoardService` 提供按序号增量同步的共享消息板与成员状态协调 | 需显式启用或由模型/用户按 `/swarm` 组织角色边界 |
| `coordinate_session`（`/teamwork`） | 同工作区多会话并发时的存在感与防踩踏 | `SessionCoordinationService` + `WorkspaceCoordinationEventBus` 维护在线状态、文件认领（Claim）、请求与交接（Handoff） | 属于协作协议与告警提醒，不替代操作系统文件锁 |
| `browser_agent` | 独立浏览器子代理（内置 Playwright / 外部 CDP / Ego Lite 定向路由） | `BrowserSubagentTool` + `BrowserSubagentSessionPool` 隔离网页观察上下文，结束自动释放控制态 | 默认禁用 `evaluate` 及文件/Shell 工具 |

持久化记录由 `JdbcSubagentStore` 写入 SQLite，前端 Agent Manager 通过 `SubagentController` 与 `AgentManagerController` 展示实时状态与用量。

源码：[SpawnAgentTool](pilot-server/src/main/java/com/pilot/server/multi/SpawnAgentTool.java)、[SubagentService](pilot-server/src/main/java/com/pilot/server/multi/SubagentService.java)、[SubagentCheckouts](pilot-server/src/main/java/com/pilot/server/multi/SubagentCheckouts.java)、[MergeAgentWorktreeTool](pilot-server/src/main/java/com/pilot/server/multi/MergeAgentWorktreeTool.java)、[JdbcSubagentStore](pilot-server/src/main/java/com/pilot/server/multi/JdbcSubagentStore.java)、[SwarmBoardService](pilot-core/src/main/java/com/pilot/core/multi/swarm/SwarmBoardService.java)、[SessionCoordinationService](pilot-core/src/main/java/com/pilot/core/coordination/SessionCoordinationService.java)。

## 12 辅助能力也有各自的问题边界

### 搜索 网页和附件

WebSearchTool 支持 `auto`（已配置搜索 API 优先：`bocha`、`tavily`、`brave`、`serper`、`exa` → 本机按需懒启动的 SearXNG → 免密钥公开只读源 Wikipedia/GitHub/StackOverflow/arXiv）多源回退，并支持出网代理配置；WebFetchTool 读取已知网页，做响应大小、类型、协议与 `PublicHttpUrls` 地址校验（区分字面量 IP 与 DNS 解析结果，兼容本地代理 fake-ip 同时继续拦截内网/回环/云元数据），并将内容标记为不可信资料。LocalSearchRuntime 可在本地按需管理 SearXNG 的源码、Python 虚拟环境和进程。

本地搜索服务本身当前不依赖 Docker；搜索引擎仍可能向外部来源请求结果。本地部署搜索服务不意味着搜索和模型调用都离线。

AttachmentService 将可解码文本内联到消息（默认保留 20,000 字符头尾），图片保存后由模型客户端按图片内容传递，其他二进制保存完整原件并支持通过 `read_attachment` 按需读取。工作区文件预览由 `UniversalFilePreviewService`（零外部进程依赖）提供 DOCX/XLSX/PPTX 结构化解析、压缩包目录清单及图片/PDF/音视频流式预览；Office 生成与读回校验由 `OfficeTool` 提供。

源码：[WebSearchTool](pilot-core/src/main/java/com/pilot/core/tool/search/WebSearchTool.java)、[WebFetchTool](pilot-core/src/main/java/com/pilot/core/tool/search/WebFetchTool.java)、[LocalSearchRuntime](pilot-server/src/main/java/com/pilot/server/search/LocalSearchRuntime.java)、[AttachmentService](pilot-server/src/main/java/com/pilot/server/attachment/AttachmentService.java)。

### 工具链准备与配置热更新

BundledRuntime 为 Python 和 Node 准备数据目录中的运行时，并让命令优先找到它们，减少“用户机器缺工具或版本不对”导致的失败。它准备的是可执行工具，不是安全沙箱，也不代表所有项目依赖都已经安装。

ModelSettings 和 PermissionSettings 从保存的设置及默认配置恢复，并提供当前生效值；模型配置代理和权限网关在后续调用读取新配置。构建时和运行时版本问题仍需分开看，例如 core 修改后只单独启动 server 可能读到本机 Maven 仓库里的旧包，启动脚本先安装依赖链就是为减少这个问题。

源码：[BundledRuntime](pilot-server/src/main/java/com/pilot/server/runtime/BundledRuntime.java)、[ModelSettings](pilot-server/src/main/java/com/pilot/server/model/ModelSettings.java)、[PermissionSettings](pilot-server/src/main/java/com/pilot/server/permission/PermissionSettings.java)、[start.sh](start.sh)、[start.cmd](start.cmd)。

### 恢复 日志 指标和数据清理

InterruptedRunRecovery 在服务启动时把上次未正常结束的运行收敛为已中断，避免页面永远显示运行中。恢复任务要求和对话记忆后可以续跑，但原来的线程和网络请求不会原地复活。

JsonlTraceRecorder 记录工具名、参数和结果摘要、权限结果分类以及耗时，适合定位某次调用。RunMetrics 汇总运行状态、事件计数和平均耗时，适合观察整体变化，但目前在内存中，重启后归零。

RetentionService 根据保留天数清理旧的事件、快照和 trace 等材料。保留策略会影响旧检查点和历史材料是否还能使用；不能把“数据库中还有会话”当成“所有早期恢复材料仍存在”。

源码：[InterruptedRunRecovery](pilot-server/src/main/java/com/pilot/server/run/InterruptedRunRecovery.java)、[JsonlTraceRecorder](pilot-core/src/main/java/com/pilot/core/trace/JsonlTraceRecorder.java)、[RunMetrics](pilot-server/src/main/java/com/pilot/server/observability/RunMetrics.java)、[RetentionService](pilot-server/src/main/java/com/pilot/server/maintenance/RetentionService.java)。

## 13 已实现机制和未来执行后端的分界

统一执行层与命令文件系统沙箱均已落地：`com.pilot.core.exec` 定义 `ExecutionBackend` 契约，提供本地后端与容器后端（容器不可用时不静默降级，`Selection.degraded()` 与 `/api/maintenance/status` 给出原因）；主会话 `run_command` 通过 `OsSandbox` 在 macOS（Seatbelt）与 Linux（bubblewrap）默认启用文件系统沙箱（默认拒写工作区外路径并保护 `.git` 关键元数据，可按 `PILOT_EXECUTION_COMMAND_NETWORK=false` 禁网），Windows 侧已定义受限令牌运行器协议（`scripts/build-windows-sandbox.ps1`），未配置运行器时回退宿主进程并明确标注未隔离。

| 方案或机制 | 解决什么问题 | 当前状态 |
| --- | --- | --- |
| PathValidator、PermissionGate、`CommandRiskGuard` | 控制文件边界、权限审批与 `AUTO` 高危命令硬红线/二次确认 | 已实现 |
| `OsSandbox`（Seatbelt / bubblewrap / Windows 运行器协议） | 限制主会话命令写入工作区外目录与篡改 `.git` 元数据（已放行 PTY 设备） | macOS/Linux 已默认启用；Windows 需独立配置运行器并待实机全量验收 |
| CommandTaskManager | 命令状态、输出、超时、取消和恢复记录 | 已实现；进程追踪有平台与脱离子进程的限制 |
| 子代理 Git Worktree 隔离与合并 | 为写子代理提供独立可读写工作树并审校合并 | 已实现（`SubagentCheckouts` / `MergeAgentWorktreeTool`）；非 Git 工作区回退路径白名单 |
| 统一执行层 `ExecutionBackend` | 把工作区、策略、进程和系统限制放到统一契约下 | 已实现（本地/容器两种后端） |
| 容器校验执行 | 为编译/测试命令提供独立文件系统、网络与资源上限 | 已接入校验门；主会话命令另由 `OsSandbox` 提供本机文件系统隔离 |

Windows 原生方案可评估受限令牌、文件 ACL、Job Objects 和 AppContainer。它们的职责不同：Job Objects 主要管理一组进程及资源，文件和网络访问还需要另外的系统机制。原生辅助程序可以随 Pilot 打包，由 Java 调用；编译工具和运行时的兼容性需要实际验证。

容器主要帮助封装执行环境、限制影响范围和管理资源。选择容器后同样需要正确配置目录、网络、身份和权限；不选择容器，也仍然要解决实际进程的这些边界。多智能体的任务依赖、记忆和验收状态则继续由 Pilot 自己负责。

机制说明：[Windows 受限令牌](https://learn.microsoft.com/en-us/windows/win32/secauthz/restricted-tokens)、[Job Objects](https://learn.microsoft.com/en-us/windows/win32/procthread/job-objects)、[AppContainer](https://learn.microsoft.com/en-us/windows/win32/secauthz/appcontainer-isolation)、[Docker 安全机制](https://docs.docker.com/engine/security/)。这些来源解释技术能力，不代表 Pilot 已经完成对应实现。

生产级分阶段工作见[多智能体生产级开发计划（归档）](docs-public/archive/MULTI_AGENT_PRODUCTION_PLAN.md)。其中原始 Linux 隔离运行器优先的排期属于早期假设；原生优先与容器可选的方向需要在执行后端原型后确定，并重新核对工期。

## 14 按问题选择源码阅读路线

### 第一遍阅读五个位置

1. [SessionController](pilot-server/src/main/java/com/pilot/server/session/SessionController.java)：先找 messages，了解页面输入怎样进入后端。实时事件从 [SessionHistoryController](pilot-server/src/main/java/com/pilot/server/session/history/SessionHistoryController.java) 查起。
2. [AgentRunService](pilot-server/src/main/java/com/pilot/server/agent/AgentRunService.java)：看 execute，理解本轮的历史、模型、工具、权限和事件出口如何装配。
3. [AgentLoop](pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java)：看循环中模型回答、工具执行、结果回填和结束判断。
4. [ToolExecutor](pilot-core/src/main/java/com/pilot/core/loop/ToolExecutor.java)：看允许、拒绝、审批和真正开始执行前的检查。
5. [EditFileTool](pilot-core/src/main/java/com/pilot/core/tool/file/EditFileTool.java)：选一项具体工具，把路径检查、快照、写入和结果串起来。

先把这五个位置连接起来，再读压缩、命令管理和多智能体，比从所有类的第一行依次阅读更省力。

### 想调整某项能力时改哪里

| 问题或需求 | 先看哪里 | 同时检查什么 |
| --- | --- | --- |
| 模型一直不调用工具 | ModelClient、工具定义、提示词 | 端点是否兼容、返回格式、所选模型实际工具能力 |
| 模型太早说完成 | CompletionGate、计划、TaskControlService | 工具检查摘要是否真实，人工验收是否仍未通过 |
| 新增一个工具 | Tool、ToolRegistry、WorkspaceToolFactory | 权限属性、参数验证、事件、快照或检查摘要、测试 |
| 文件读错或改错 | PathValidator、ReadFileTool、EditFileTool | 工作区绑定、链接、唯一匹配和并发外部修改 |
| 运行中消息去向不对 | SessionController、AgentRunService、QueuedMessageRepository | Queue 与 Steer、runId 是否过期、队列交接 |
| 后台服务停不干净 | CommandTaskManager、RunCommandTool | 进程归属、后代追踪、包装进程、脱离进程和平台差异 |
| 页面重复消息或断线后状态不对 | SessionService、聚合快照控制器、前端 `store/run-state.ts`、`lib/workbench-sync.ts` | 持久序号、游标、去重、`event:heartbeat` 与活跃运行校准 |
| 长会话忘记要求 | ContextBudget、ContextCompactor、TaskControlService | 摘要保留内容、原始目标注入、重要文件是否复读 |
| 回退覆盖了人工修改或不可用 | RunSnapshotService、ShadowGitSnapshotStore、CheckpointController | 内容指纹、快照范围、保留策略和工作区互斥 |
| 子代理或蜂群协作边界问题 | SubagentService、SubagentCheckouts、SwarmBoardService、SessionCoordinationService | Git Worktree 隔离、取消级联、工作区认领与权限裁剪 |
| 浏览器自动化或 Ego Lite 桥接异常 | BrowserRuntime、EgoBrowserBackend、BrowserSubagentTool、BrowserControlService | 引擎模式、`/ego-browser` 单轮路由、`releaseTurnControl`、主机名单与 CDP 护栏 |
| 要加入操作系统级隔离 | `com.pilot.core.exec`（ExecutionBackend、OsSandbox、ContainerExecutionBackend） | 系统权限、网络、工具链、路径映射、进程树、故障恢复 |

### 测试各自证明什么

| 测试层次 | 典型位置 | 能证明什么 |
| --- | --- | --- |
| 核心单元测试 | `pilot-core/src/test/java/` | 工具、权限、循环、压缩、代码图谱、验证适配器和领域规则在给定输入下的行为 |
| 服务与 API 测试 | `pilot-server/src/test/java/` | 请求、持久化、队列、恢复、检查点、技能发现、Ego Lite 桥接与服务装配的协作 |
| 前端纯逻辑与冒烟测试 | `pilot-web/frontend/scripts/*.test.mjs` 与 `*-smoke.mjs` | 事件去重、diff、斜杠命令、技能回落、侧栏状态、队列与附件等逻辑及界面烟测 |
| 桌面宿主与移动端测试 | `pilot-desktop/test/`、`pilot-mobile/` | 桌面安全边界、窗口与剪贴板桥接、移动端传输与连接桥 |
| 真实模型任务评估 | `evaluation/` 中的规格与结果 | 在冻结项目上能否完成真实开发任务及其成本和失败方式 |

统一本地验证入口为 `node scripts/dev-verify.mjs [--quick|--docs|--frontend|--desktop|--backend|--all]`。单独运行 Java 测试用根目录 `bash mvnw test`（Windows 用 `mvnw.cmd test`）；前端纯逻辑测试在 `pilot-web/frontend` 下执行 `npm run test:unit` 或 `node --import ./scripts/register-typescript.mjs --test scripts/*.test.mjs`。测试需要的本机端口、进程和运行时环境应与产品需求一起准备。

当前 evaluation 目录包含测试映射和评估记录，它明确区分自动化测试与尚待开展的真实模型评估。开发时应把新增机制对应到失败用例和实际任务，不把单测全绿写成已经达到生产级任务成功率。

## 15 后续怎样维护这些文档

| 文档 | 用途 | 什么时候更新 |
| --- | --- | --- |
| [README](README.md) | 启动、常用入口、配置和当前限制 | 安装方式、命令、接口或用户可见行为变化 |
| 本指南 | 模块职责、技术作用、完整流程和能力边界 | 新增或替换模块、状态归属或实现技术 |
| [新人接手地图](ONBOARDING.md) | 当前模块地图、主链路入口与开发验证命令 | 模块职责或验证命令变化 |
| [产品计划（归档）](docs-public/archive/PRODUCT_PLAN.md) | 早期产品定位与历史路线追溯 | 仅历史归档 |
| [多智能体生产级开发计划（归档）](docs-public/archive/MULTI_AGENT_PRODUCTION_PLAN.md) | 早期多智能体分阶段计划 | 仅历史归档 |
| [评估任务](evaluation/TASKS.md)与[评估报告](evaluation/REPORT.md) | 如何测试、实际执行结果和覆盖缺口 | 新增任务、冻结评估基线或完成一轮实测 |

新增模块时至少回答四个问题：它解决了什么具体问题，为什么放在这一层，输入和输出归谁所有，失败或重启后怎么办。说明已实现能力时给源码入口；说明未来能力时标明待验证，避免后来的人从规划中推断出不存在的实现。

## 16 可靠性、隔离与可观测性的实现位置

这一节记录本轮补齐的工程能力与仍然存在的边界，避免把「有代码」误读成「已经生产可用」。

| 能力 | 源码入口 | 关键约束 |
| --- | --- | --- |
| 可恢复调度状态 | `RunCheckpoint`、`RunCheckpointRepository`、`JdbcRunCheckpointRepository`、`RunStateTracker` | 事件回答「发生过什么」，检查点回答「下一步做什么」；每次工具开始/结束、审批、重试都推进检查点 |
| 租约与安全接管 | `RunStateTracker.begin/claimLease/heartbeat/recoverAfterRestart` | 同一会话同一时刻只允许一个实例推进；租约过期或释放后才能接管；启动恢复只收敛为中断，不自动重放工具 |
| 工具调用幂等 | `ToolCallJournal`、`JdbcToolCallJournal`、`ToolExecutor.withJournal` | 只对写文件重放，且要求文件现状与写入后指纹一致；命令重跑是预期行为，永不重放 |
| 执行隔离 | `com.pilot.core.exec` 下的 `OsSandbox`、`ExecutionBackend`、`LocalExecutionBackend`、`ContainerExecutionBackend` | macOS/Linux 主会话命令默认走 Seatbelt/bubblewrap；容器校验不支持静默降级；Windows 受限运行器需显式配置 |
| 浏览器自动化与证据 | `BrowserRuntime`、`EgoBrowserBackend`、`BrowserTool`、`BrowserSubagentTool`、`BrowserEvidenceService`、`ego-bridge-template.mjs` | 支持内置 Playwright（同源 `iframe`/Shadow DOM 穿透与 `.replay.json` 录像回放）、外部 CDP 与可选 Ego Lite 单轮定向路由（`forEgoSession` / `releaseTurnControl`）及完成凭证归档 |
| 结构化校验与证据绑定 | `VerifyCoordinator`、`VerifyAdapter`、`ValidationLedger`、`ValidationEvidence`、`WorkspaceFingerprint` | 直接解析 Maven/Node 等机器测试报告；证据绑定候选工作区指纹、命令与运行，代码变化后旧证据自动失效 |
| 重试与长任务韧性 | `RetryBudget`、`AgentLoop`、`RunRetrying`、`ActiveRunAwakeGuard`、`AgentRunService` | HTTP 429/5xx 分级退避与 `Retry-After` 识别、跨平台防休眠守卫与唤醒后租约补偿、瞬态断网有界自动重连；余额与鉴权错误立即失败 |
| 模型兼容契约 | `pilot-core/src/test/resources/model-contract/`、`ModelContractTest` | 脱敏样本覆盖 OpenAI/Anthropic 鉴权、余额、限流、网关错误、流式中断、结构异常 |
| 诊断与脱敏 | `TaskDiagnosticsService`、`DiagnosticsExportService`、`SecretScrubber`、`/api/diagnostics/export` | 只读汇总与一键导出 `sanitized=true` 诊断包；全链路密钥脱敏；POSIX 下数据库与请求落盘默认 `0600` |
| 数据生命周期 | `BackupService`、`RestoreService`、`RetentionService`、`StorageHealthService`、`/api/maintenance/*` | 备份用 `VACUUM INTO`；恢复只能停服务后原子交换；快照目录默认 1024 MB 上限自动回收 |
| 远程访问边界 | `SecurityProperties`、`AccessControl`、`RemoteAccessFilter`、`AccessAudit` | 默认仅回环；令牌模式需显式配置；来源校验与限流；拒绝写审计 |
| 跨平台与三端 CI | `.github/workflows/ci.yml`、`CrossPlatformPathTest`、`scripts/dev-verify.mjs` | 三平台跑完整 Java/前端/桌面测试，Linux 跑容器校验构建，Android 跑 API 26/35 仪表测试 |
| 真实模型评估 | `evaluation/harness/tasks.json`、`runner.mjs`、`metrics.mjs` | 外部验收命令未执行就不算成功；记录模型/提示词/工具版本以便横向比较 |

仍然明确没有做到的：

1. 多实例集群调度：租约依赖共享 SQLite，跨机器部署没有协调层。
2. Windows 原生沙箱的全量实机验收与主会话 `run_command` 的容器化：需要路径映射、工具链镜像、停止语义与后代进程归属。
3. 远程访问的多用户与权限模型：只有单一共享令牌。
4. 真实任务集的 fixture 仓库与实测数据：harness 已可运行，但 fixtures 需要按任务补充后才能给出能力结论。
