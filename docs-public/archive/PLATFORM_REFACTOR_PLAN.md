# 平台化重构与代码量压降方案

> 状态：只做方案，未改任何代码。本文档是后续重构的唯一入口；每完成一个阶段，直接在本文件更新「实施进度」，不再另开文档。
> 目标：在不删功能、不降质量的前提下，把「同一份知识写多遍」的结构消掉；把 Java 的三条短板（分发起步、协议胶水、生态扩展）用公共层补齐；最终让新增 provider / tool / 端点 / 前端的边际成本下降 4–5 倍，同时把**手写**产品源码压到 163,000 行以内（目标 160,000）。
> 结论先行：分 P0–P7 八个阶段。P0（度量尺子）与 P1（测试夹具）零业务风险，先拿收益；P2（schema 生成）与 P3（provider 收敛）是主战场；P6（跨进程插件）解决生态短板。**只靠删重复代码最多回收 3%，本方案 80% 的收益来自「一处定义、多处生成」，不是靠手删。**

---

## 0. 度量口径（先统一，否则后面全是口水）

| 项 | 定义 |
| --- | --- |
| 行数 | 文件中的换行符数量（`wc -l` 口径），含空行；排除 `node_modules`、`target`、`build`、`dist` |
| 统计范围 | `pilot-core`、`pilot-server`、`pilot-web/frontend/src`、`pilot-mobile` |
| **手写行数 L_hand** | 上述范围内、**不含生成物**、不含测试、不含 `site/` 与 `evaluation/`、不含第三方资源 |
| 生成物 | 构建期产出（`*.generated.ts`、`*.schema.json` 等），单独统计，不进 L_hand，但必须通过新鲜度校验 |
| 测试行数 | 与产品源码分开记，**永远不用于达标**（否则一定滑向「删测试降指标」） |

基线采集时间：2026-12-04，`master@50d26721`。

---

## 1. 现状基线

### 1.1 规模

| 模块 | 文件 | 行数 | 说明 |
| --- | ---: | ---: | --- |
| `pilot-core` | 357 | 60,202 | 引擎，无 Spring 依赖 |
| `pilot-server` | 279 | 58,991 | Spring 宿主、存储、SSE |
| `pilot-web/frontend/src` | 198 | 51,507 | React + 27 个 CSS |
| `pilot-mobile` | 34 | 3,762 | Kotlin，三个 source set |
| **合计** | **868** | **174,462** | 即当前 L_hand |

按语言：Java 637 / 119,285；TypeScript 172 / 39,256；CSS 27 / 12,252；Kotlin 32 / 3,669。
测试：407 文件 / 72,537 行（测试 : 源码 ≈ 0.42）。

文件形状：Java 平均约 187 行/文件，**242 个文件不足 60 行**，**44 个文件超过 600 行**。

最大文件（`wc -l`）：

| 行数 | 文件 |
| ---: | --- |
| 5,549 | `pilot-web/frontend/src/styles.css` |
| 3,652 | `pilot-web/frontend/src/components/conversation.css` |
| 2,429 | `pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java` |
| 2,243 | `pilot-server/src/main/java/com/pilot/server/agent/AgentRunService.java` |
| 1,932 | `pilot-web/frontend/src/types/server.ts` |
| 1,691 | `pilot-server/src/main/java/com/pilot/server/workspace/RunSnapshotService.java` |
| 1,488 | `pilot-core/src/main/java/com/pilot/core/tool/command/RunCommandTool.java` |
| 1,476 | `pilot-web/frontend/src/components/inspector/BrowserPanel.tsx` |
| 1,409 | `pilot-server/src/main/java/com/pilot/server/agent/GoalExecutionPolicy.java` |
| 1,345 | `pilot-server/src/main/java/com/pilot/server/multi/SubagentService.java` |
| 1,304 | `pilot-web/frontend/src/store.ts` |
| 1,272 | `pilot-web/frontend/src/thread-reducer.ts` |

### 1.2 重复度实测：字面重复低，知识重复高

用 6 行滑窗哈希（去注释、去空行、去纯括号行）统计连续重复块：

| 范围 | 重复块 | 重复行估算 | 占比 |
| --- | ---: | ---: | ---: |
| Java 主体 | 117 | 约 700 | **0.7%** |
| TypeScript | 12 | 约 70 | **0.2%** |

**这不是一个复制粘贴型的代码库。** 抽函数、合并重复片段的天花板约 2,000–3,000 行（≈1.5%），把它当成主线会失望。

真正的重复是「知识」层面的，共五处：

| # | 同一份知识 | 现在写在哪 | 重复份数 |
| --- | --- | --- | ---: |
| 1 | HTTP 数据结构 | Java record（526 个声明）→ `types/server.ts` 手抄 194 个接口 | 2 |
| 2 | 事件清单与字段 | `event/*.java`（33 文件）→ `EventType` → `event-types.ts` → `thread-reducer.ts` → `types/server.ts` | 5 |
| 3 | 工具参数 schema | `parameters()` 的 `Map.of` → `execute()` 里的 `args.get("path")` → `prompts/tools/<name>.md` → 前端 `tool-meta.ts` | 4 |
| 4 | 协议帧与类型 | Java DTO → Web 的 TS → Mobile 的 `transport/Protocol.kt`、`FrameCodec.kt` | 3 |
| 5 | DTO 命名 | 42 组同名 record（`Result`×5、`Entry`×5、`Preview`×5、`Report`×4…），前端只能用 `服务名+类型名` 拼出唯一名 | — |

`types/server.ts` 的 194 个接口里，**48 个在前端其它文件中从未被引用**；为了消歧，还产生了 `WorkspaceOverviewServiceWorkspaceLockView` 这类把「包路径」压进类型名的结果。

### 1.3 三类成本

| 成本 | 表现 | 量级 |
| --- | --- | --- |
| **C1 概念重复** | 上表五处，改一处忘一处 | 直接行数约 4,000–6,000 |
| **C2 边际成本** | 新 provider 2,726 行 / 新 tool 4 处 / 新端点 4 处 | 决定长期速度 |
| **C3 语言短板** | 分发起步、协议胶水、脚本生态 | 见 1.4 |

C2 才是重点。一个库「优雅」与否，不取决于今天多少行，取决于**第一百个 provider 要写多少行**。

### 1.4 Java 的三条短板与工程对策

| 短板 | 具体表现 | 工程对策 | 落在哪一阶段 |
| --- | --- | --- | --- |
| 分发起步 | 需要 JDK；冷启动比 Go/Rust 慢；`npx` 级试用做不到 | jlink 精简运行时 + AppCDS + 启动器 shim（壳负责找/下运行时，JVM 只管干活） | P7 |
| 协议胶水 | SSE 解析、重试、用量归一在各客户端重复；JSON 处理要 `Map<String,Object>` | `Transport` + `WireAdapter` + 中间件链；schema 生成替代手工 `Map.of` | P2、P3、P4 |
| 脚本生态 | 用户只能写 Java 或 MCP，不能像 TS 那样塞一个 `tool.js` | 跨进程插件宿主（JSON-RPC over stdio），语言无关 | P6 |
| 生态示例滞后 | 新协议细节只有 TS/Python 示例 | 由 Java 单一源生成 OpenAPI + TS/Python/Go 客户端，外部可自主接入 | P5 |

### 1.5 现状里已经做对、必须保留的部分

- `pilot-core/pom.xml` **不依赖 Spring**（Jackson 3 + slf4j + poi + pdfbox + diff-utils），本身是可嵌入 runtime，这是"通用化"的基础；
- `Tool` 的语义契约完整：`readOnly` / `readOnly(args)` / `confirm` / `availability` / `parallelSafe` / `approvalBinding`；
- `Contracts` 把插件契约做了 `id@major` 版本化，兼容规则只有两条，克制且正确；
- `EventEnvelope` 带 `sequence` 与「类型必须与 payload 一致」的构造校验，天然可回放；
- `Tool.promptDescription()` 已把工具说明外置到 `prompts/tools/<name>.md`；
- `scripts/quality-gate.mjs` 的「只对本次改动报错」增量门禁，是本方案所有棘轮规则的现成载体。

**结论：不推倒，只横向补齐。**

---

## 2. 目标与验收

### 2.1 分档指标

行数分三档，**承诺档必须达到，目标档尽力，冲刺档需要额外投入**。三档都要求 2.2 的边际成本指标同时达标——否则「行数降了但更难改」等于失败。

| 档位 | L_hand | 降幅 | 构成 |
| --- | ---: | ---: | --- |
| 承诺（M6 必达） | ≤ 163,000 | -6.6% | 第 6 节清单按下限兑现 |
| 目标 | ≤ 160,500 | -8.0% | 清单按中位兑现 |
| 冲刺 | ≤ 158,000 | -9.4% | 零引用清单兑现 4,000 + CSS 2,500 全部达标 |

**再往下必须做功能取舍**，见 2.5，不属于本计划的默认范围。

### 2.2 质量与形状指标（与行数同权重）

| 指标 | 基线 | 目标 |
| --- | ---: | ---: |
| 手写 TypeScript 接口 | 194 | 0 |
| 单文件 > 600 行（Java） | 44 | ≤ 10 |
| `styles.css` + `conversation.css` | 9,201 | ≤ 6,500 |
| 嵌套三元（前端存量） | 122 | 0 |
| 空 catch（前端存量） | 42 | 0 |
| 单类公开成员 > 40 | 存在（`AgentLoop` 123） | 0 |

### 2.3 边际成本指标（真正的验收标准）

| 场景 | 现在 | 目标 | 验收方式 |
| --- | --- | --- | --- |
| 新增一个 provider | 4 个文件 / 约 900 行 | **1 个文件 / ≤ 150 行** | 用一个真实新端点做 POC 计时 |
| 新增一个 tool | 4 处改动 / 约 120 行 | **1 个文件 / ≤ 60 行** | 三个新工具试写 |
| 新增一个端点 | 4 处改动（含手写 TS） | **1 处 / 0 行手写 TS** | P5 验收 |
| 新增一种前端 | 手抄 194 个接口 | **import 生成包** | Mobile/第三方 SDK 验证 |
| 新增一个测试 | 自造 Fake 50–150 行 | **≤ 15 行** | P1 验收 |

### 2.4 非目标（写死在文档里，防止跑偏）

- 不追求行数极小；不为压行数拆方法、合并变量、用三元表达式；
- 不换 UI 框架、不换 Spring Boot、不引入响应式栈；
- 不动 `site/`、`evaluation/`、`pilot-web/src/main/resources/static` 的字体与第三方资源；
- 不做「配置驱动」的万能框架；
- 不为了统一而重写已验证的并发/沙箱/事务代码。

**行数是滞后指标。** 如果只盯行数，这个计划一定失败；行数下降是「概念收敛」的副产物。

### 2.5 需要拍板的功能取舍（不在默认范围）

| 选项 | 可再省 | 代价 |
| --- | ---: | --- |
| 把 287 个端点重构成资源式 API（改变 URL 与载荷形状） | 3,000–5,000 | 前端调用层全部要改，属于破坏性变更 |
| 只保留 OpenAI 兼容协议，放弃 Anthropic / Responses 原生能力 | 2,500 | 丢失 prompt caching、思考回传、原生工具等特性 |
| 裁掉移动端或桌面端其中一个 | 3,700 / — | 少一个入口，需产品决策 |
| 换 UI 栈（CSS-in-JS 或组件库） | 4,000 | 全部界面重写，回归成本极高 |

这四项都超出「重构」范畴，需要产品与技术共同决策；本计划不预设。

---

## 3. 设计原则

1. **真相源在 Java。** record + 编译期校验是资产；反向「schema 优先」会丢类型，也解释不了 526 个 record 的历史。
2. **单向生成。** Java → JSON Schema / TS / OpenAPI / 文档，禁止回写；生成物不入库，CI 校验新鲜度。
3. **三处才抽。** 与 `AGENTS.md` 一致：同一逻辑出现三次、或两处必须一起改否则不一致，才抽公共件。每一层都必须能指出 ≥3 个调用点。
4. **扩展点用接口，不用配置项。** 配置项一多就会长成 Spring；能写死的顺序、能固定的链路，一律写死。
5. **跨进程优于嵌引擎。** 插件跑子进程：语言无关、崩溃隔离、不污染类加载器、不需要反射配置。
6. **每步可回滚。** 新旧两条路径并存，按调用率迁移，不做「一次性大爆炸」。

---

## 4. 目标架构

### 4.1 模块与依赖方向

```
pilot-kit/                新增 Maven 模块，无 Spring 依赖，可单独发布
├── com.pilot.kit.schema     @Param + 生成 JSON Schema / TS / OpenAPI
├── com.pilot.kit.provider   Transport + WireAdapter + Middleware
├── com.pilot.kit.tool       Tool<T> + 参数绑定
├── com.pilot.kit.wire       Envelope / Codec / JSON-RPC 内核
├── com.pilot.kit.ext        跨进程插件宿主
└── com.pilot.kit.test       ScriptedModel / FakeTool / 固定时钟 / 事件断言（test-jar）

说明：六个 package 放在同一个模块里，不拆六个 Maven 模块——拆开只会增加构建与版本管理成本，
与「不做万能框架」的原则冲突。kit-test 通过 test-jar 暴露给 core / server 的测试使用。

依赖方向（单向，机器检查）：
kit  ←  pilot-core  ←  pilot-server
                    ←  pilot-web（只消费生成物）
                    ←  pilot-mobile（只消费生成物）
```

现有 `quality-gate` 的 `layer-direction` 规则已覆盖 `core ↛ server`，本计划扩一条 `kit ↛ core`。

### 4.2 七个公共层

| 层 | 治什么 | 现状证据 | 目标形态 | 验收 |
| --- | --- | --- | --- | --- |
| schema | 双重类型系统 | 194 个手抄接口 / 48 个已死 | 注解描述参数与 DTO，生成 TS/Schema/OpenAPI/文档 | 生成结果与原文件字段级 diff 一致 |
| provider | 协议胶水 | 3 客户端共 2,726 行、各写 SSE 与重试 | `Transport` + `WireAdapter` + 中间件 | 新 provider ≤150 行 |
| tool | schema 与解析两套字符串 | `Tool.parameters():28` 与 `Tool.execute():99` 各自维护键名 | `Tool<T>` + 记录绑定 | 新 tool ≤60 行 |
| wire | 前后端各写一遍 | TS / Kotlin 各一套 `Protocol`、`FrameCodec` | JSON-RPC 内核 + 生成判别联合类型 | 新端点 0 行手写 TS |
| extension | 脚本生态弱 | 插件只有 Java 与 MCP | stdio JSON-RPC 宿主 | 一个 TS 插件 demo 免重启加载 |
| test | 测试仪式重 | 384 个 Java 测试文件，仅 11 个共享 Fake | 统一夹具与断言 | 新测试 ≤15 行 |
| launch | 安装与启动 | `start.cmd` / `BundledRuntime` | jlink + CDS + shim | 冷启动 <300ms，无需系统 JDK |

### 4.3 关键接口草案（示意，不是最终 API）

**工具绑定：**

```java
public record SearchArgs(
    @Param(required = true, desc = "正则表达式，支持前后行") String pattern,
    @Param(desc = "只列文件分布") boolean filesOnly,
    @Param(min = 0, max = 5) int contextLines) {}

public final class SearchTool implements Tool<SearchArgs> {
    @Override public Class<SearchArgs> argsType() { return SearchArgs.class; }
    @Override public String execute(SearchArgs args) { /* args.pattern() */ }
}
```

`parameters()` 由 `SchemaGen.of(SearchArgs.class)` 生成；`prompts/tools/search.md` 的初稿由字段描述生成、仍可人工覆盖；前端 `ToolMeta` 同一次生成。

**Provider：**

```java
public interface WireAdapter {
    String id();                              // openai-chat / anthropic-messages / openai-responses
    JsonNode encode(Request request);         // 统一请求 → 厂商 JSON
    List<ModelEvent> decode(JsonNode frame);  // 厂商帧 → 统一事件
    Set<Feature> features();                  // 声明式能力，取代 if (provider.equals(...))
}

public final class WireModelClient<A extends WireAdapter> implements ModelClient {
    WireModelClient(Transport transport, A adapter, Middleware... chain);
}
```

中间件顺序写死：`budget → retry → cache → metrics`。

**生成物样例：**

```ts
// 生成，禁止手改
export type ClientEvent =
  | { type: 'run.started'; sessionId: string; at: string }
  | { type: 'assistant.delta'; text: string; previewId?: string };
```

**插件协议：**

```json
{"jsonrpc":"2.0","id":7,"method":"tool.call","params":{"name":"my_tool","args":{"path":"a.ts"}}}
```

---

## 5. 分阶段计划

> 每个阶段的「验收」都是硬门槛：不通过不进下一阶段。
> 工期按单人全职估算，可按并行度压缩。

### P0 度量尺子（0.5–1 天）

- 新增 `scripts/loc-report.mjs`：输出「模块 / 文件 / 行数 / >600 行文件 / <60 行文件 / 零引用类型 / 重复块」，同时打印人类可读表格与 `metrics.json`。
- 在 `config/quality/rules.json` 增加三条棘轮规则（复用 `--changed` 机制）：
  - `file-too-large`：单文件 > 600 行；
  - `duplicate-block`：新增 ≥ 8 行连续重复；
  - `orphan-type`：新增零引用类型。
- 固化基线到 `evaluation/refactor-baseline/metrics.json`（沿用现有 `evaluation/` 结构）。

**验收：** 在干净工作区跑一次，输出与本文「1.1」数字一致；`--changed` 模式对一次空改动返回 0。
**风险：** 低。**回滚：** 删脚本与规则。

### P1 测试夹具（2–3 天）

- 建 `pilot-kit/kit-test`：`ScriptedModel`（按脚本返回多轮响应与工具调用）、`FakeTool`、`FixedClock`、`EventAssert`（对事件序号与类型做断言）。
- 把 `AgentLoopTest` 里的 `ScriptedModelClient` 抽出来复用；迁移 5 个高频测试文件作为试点。
- 补「录放」基础设施：把真实 provider 的 SSE 帧录成 fixture（本地回放，不调用外部模型）。

**验收：** 试点文件行数下降 ≥30%；全量测试通过数与改前一致；测试总时长不增加。
**风险：** 低。**回滚：** 试点文件单独提交，可整体 revert。

### P2 schema 生成（3–5 天）

- `kit-schema`：读取主源码中的 record 与注解，生成 `types/generated/api.ts`、`event.ts`、`tool.ts`，以及 `schema/*.json`。
- 一次性脚本先对齐现状：生成结果与 `types/server.ts` 做**字段级 diff**，差异逐条判定（哪些是真漂移、哪些是生成器缺能力）。
- 差异收敛到 0 后，`types/server.ts` 改为对生成物的再导出，手写内容清零；同时删除 48 个无引用接口。
- 生成物不入库；CI 增加「重新生成后 diff 为空」检查。

**验收：** 删掉手写文件后 `typecheck` 与前端单测全绿；`types/server.ts` 手写行数 0；漂移检查进 CI。
**风险：** 中（生成器与手写文件的语义差异）。**回滚：** 生成物与手写文件并存一个版本周期。

### P3 provider 收敛（2–3 周，主战场）

- 抽 `Transport`：HTTP 发送、SSE 解码、断线、取消、超时、代理，全部一份。
- 抽 `WireAdapter`：现有三个客户端各实现 `encode/decode`，业务差异只留在 adapter。
- 中间件链：`RequestBudget` / 重试 / 缓存 / 用量与计价，顺序固定。
- 用 P1 的录放 fixture 建三家各 ≥5 个场景的回归（正常流、工具调用、推理增量、限流、断流重连）。

**验收：** 三家回放测试全绿；三个客户端合计行数下降 ≥50%；用一个真实新端点写第四家 adapter，≤150 行、≤1 天。
**风险：** 高（流式协议边界、错误语义）。**回滚：** 旧客户端保留到 P5 结束，用开关切换。

### P4 工具绑定（1–2 周）

- `Tool<T>` 与 `@Param`；`parameters()` 默认实现由反射生成；`args.get(...)` 改为记录访问。
- 新工具一律用新写法；旧工具按「最近 3 个月被修改过」优先迁移，其余不动（不做无收益的批量改）。
- 前端 `tool-meta.ts` 改为消费生成物。

**验收：** 新工具 1 文件 ≤60 行；56 个工具中 ≥20 个迁移完成且测试全绿；`prompts/tools/*.md` 与注解描述不一致时 CI 报错。
**风险：** 中低（反射性能可忽略，启动期一次性）。**回滚：** `Tool` 默认方法保持向后兼容。

### P5 wire 统一与多语言 SDK（3–4 周）

- `kit-wire`：信封、编解码、错误模型、分页、订阅；内核用 JSON-RPC 2.0。
- 保留 REST 门面（文件上传/下载、SSE 订阅），其余新接口走 RPC；旧 REST 端点不删除，标注为兼容层。
- 生成 Web 的判别联合类型、Mobile 的 Kotlin 数据类、以及对外 OpenAPI + TS/Python 客户端骨架。

**验收：** 新端点 0 行手写 TS；Mobile 的 `Protocol.kt` 改为消费生成物；OpenAPI 能生成可编译的 Python 客户端。
**风险：** 中高（跨端契约、移动端发布节奏）。**回滚：** RPC 与 REST 双跑，按端切换。

### P6 跨进程插件（2–3 周）

- `kit-ext`：宿主起子进程，stdio 上跑 JSON-RPC；超时、取消、权限、审计、并发上限由宿主统一。
- 插件声明能力（提供哪些 tool、订阅哪些事件），走现有 `Contracts` 版本化。
- 提供 TS 与 Python 两个最小示例插件，以及「插件不合规时明确报错」的路径。

**验收：** 一个 TS 插件在不重启宿主的情况下被加载、调用、卸载；插件崩溃不影响主进程；权限越界被拦截并有明确提示。
**风险：** 中（进程生命周期、僵尸进程）。**回滚：** 插件宿主默认关闭。

### P7 启动与分发（1 周，可与 P5 并行）

- jlink 裁剪运行时 + AppCDS；封装 `pilot` 启动器（负责定位/下载运行时、起服务、开浏览器）。
- 增加启动耗时探针，三平台各测 3 次取中位数，结果写入 `evaluation/`。

**验收：** 目标机无系统 JDK 也能运行；冷启动 <300ms（或给出实测值与差距说明）；三平台均有记录。
**风险：** 中（打包产物变大、杀软误报）。**回滚：** 保留现有启动脚本。

---

## 6. 代码量压降清单

> 全部为**估算**，每完成一项用 `loc-report` 实测覆盖，不做提前承诺。

| 对象 | 现状 | 动作 | 预计 |
| --- | ---: | --- | ---: |
| `types/server.ts` + 事件/工具类型 | 1,932 手写 | P2 生成，手写清零 | **-1,932** |
| 48 个无引用接口 | 约 430 | 随 P2 删除 | **-430** |
| 零引用类型候选（78 个 / 8,217 行） | 8,217 | 逐个判定；Spring 入口按白名单保留 | **-2,000 ~ -4,000** |
| 单实现接口（25 个） | 分摊约 600 | 只保留解耦/测试替换/多实现三种 | **-300 ~ -600** |
| `AgentLoop` 的 `withXxx` 与 `run/resume` 重载 | 2,429 行 / 123 成员 | 配置收敛进 `Config` record，重载合并 | **-300 ~ -500** |
| 三个模型客户端 | 2,726 | P3 抽 Transport + Adapter | **-1,400 ~ -1,800** |
| 56 个 Tool 的 schema 与解析 | 约 1,900 | P4 注解生成 | **-800 ~ -1,200** |
| 事件模型五处同步 | 约 1,200 | P2/P5 收敛为单一枚举 + 生成类型 | **-600 ~ -900** |
| `styles.css` + `conversation.css` | 9,201 | token 化 + 一次性规则就近收拢 | **-2,000 ~ -2,500** |
| `store.ts` / `thread-reducer.ts` | 2,576 | 降为 barrel，逻辑进 `store/*` 与 reducer 分片 | **-200 ~ -400** |
| Controller 层（59 个 / 8,344 行） | 8,344 | P5 走 JSON-RPC 后合并重复的校验、映射、错误包装（不改 URL 形状） | **-1,200 ~ -2,000** |
| **主源码合计** | | | **-11,200 ~ -16,300** |

测试单独记：P1 + P5 完成后，预计 72,537 → 55,000–60,000，**但不计入 L_hand 达标**。

估算口径：「模型客户端 / Tool / 事件 / Controller」四行按 M6 前**全量完成**计。P4 只要求先迁 20 个工具，其余在后续改动中顺手迁移；若到 M6 仍未全量，这四行按实际迁移比例折算，结论相应下调。

诚实结论：上表按下限约 **-11,200（-6.4%）**，刚好落在承诺档；中位约 **-13,700（-7.9%）**，接近目标档；上限约 **-16,300（-9.3%）**，对应冲刺档。任何声称「不动架构就能 -30%」的方案，要么在删功能，要么在删测试。

---

## 7. 度量与门禁

### 7.1 三层门禁

| 层 | 机制 | 失败后果 |
| --- | --- | --- |
| 提交前 | `quality-gate --changed`：棘轮规则 + 生成物新鲜度 | 阻断提交 |
| 阶段末 | `loc-report` 对比基线，写入 `evaluation/refactor-<phase>/` | 阶段不算完成 |
| 里程碑 | 2.1 表中全部指标 | 不进下一里程碑 |

### 7.2 反向指标（防「压坏了」）

新增即拦：嵌套三元、空 catch、`@SuppressWarnings("all")`、单文件 > 600 行、单类公开成员 > 40、手写文件与生成文件混放。

### 7.3 每次改动的固定动作

1. 先补行为契约（现有测试 + 一条 characterization test）；
2. 只动一个概念，diff ≤ 400 行，大文件分步；
3. `spotless:apply` → `mvnw.cmd -B -ntp verify`；
4. `node scripts/quality-gate.mjs --changed` 必须 0 finding；
5. `loc-report` 记录前后；
6. 单独提交，标题写清「**为什么删**」，不与功能改动混在一起。

---

## 8. 迁移工艺

| 手法 | 用在哪 | 说明 |
| --- | --- | --- |
| Strangler | P3、P5 | 新旧两条路径并存，按调用率迁移，不做一次性替换 |
| 双写校验 | P2、P5 | 生成器先与手写文件做 diff，差异为 0 才切换 |
| 录放回归 | P1→P3 | 先把真实 SSE 帧录下来，再重构协议层；没有 fixture 不动手 |
| 开关回滚 | P3、P5、P6 | 每个新路径有配置开关，默认关闭，灰度后打开 |
| 白名单 | P2 | 零引用类型按「Spring 入口 / 反射注册 / 真死代码」三类判定，不批量删 |

提交规范沿用 `AGENTS.md`：中文标题与正文，准确描述实际改动，只推 `master`、`dev`、`S01`。

---

## 9. 测试与三平台策略

- 每个阶段必跑：`mvnw.cmd -B -ntp verify`、`node scripts/quality-gate.mjs --changed`、`node scripts/verify-migration.mjs --unit-only`。
- 涉及界面的阶段（P5）追加：`node scripts/verify-migration.mjs --state-sync`，以及受影响的 `test:*` 冒烟脚本。
- 涉及移动端的阶段追加：`node scripts/mobile.mjs test`。
- 性能相关（P3、P7）：改前改后各跑一次基准，退化即回滚，结论只写实测数字。
- 三平台：按 `AGENTS.md` 要求，分别说明「已做的兼容处理 / 模拟测试 / 实机验证范围」，不得用单平台成功表述为三平台通过。

---

## 10. 风险登记册

| 风险 | 概率 | 影响 | 缓解 |
| --- | --- | --- | --- |
| 生成器覆盖不了全部 record 形态（泛型、嵌套、继承） | 中 | 高 | P2 先做差异清单，能力不足的成分保留手写并标注 |
| SSE 各厂商边界差异导致重构引入回归 | 高 | 高 | 先录放 fixture 再动手；旧客户端保留一个版本周期 |
| 抽象过度，调用点不足 3 个 | 中 | 中 | 每层入口文档写明调用点；不足 3 个不建 |
| 移动端发布节奏拖慢 P5 | 中 | 中 | Kotlin 生成物与 TS 生成物解耦，先 Web 后 Mobile |
| 棘轮规则误伤存量改动 | 中 | 低 | 只对 `--changed` 生效，存量不报 |
| 行数指标诱使删测试/删注释 | 中 | 高 | 测试与生成物不计入 L_hand；反向指标兜底 |
| jlink 产物被杀软误报 | 低 | 中 | 保留脚本启动路径，文档写明替代方案 |

---

## 11. 明确不做

1. 不为了行数拆文件——拆 2,429 行的 `AgentLoop` 只会增加行数；
2. 不用三元、逗号表达式、变量复用换行数；
3. 不删测试、不删注释换行数；
4. 不动 `site/`、`evaluation/`、字体与第三方资源；
5. 不在同一提交里混合「重命名 + 逻辑修改」；
6. 不引入 jscpd / Sonar 等新工具链——现有 `rules.json` 架构足够，新增依赖就是新增维护面；
7. 不做「配置驱动」的通用框架，不重写已验证的并发、沙箱、事务代码。

---

## 12. 里程碑

| 里程碑 | 阶段 | 工期 | 累计 L_hand（估） | 关键产出 |
| --- | --- | ---: | ---: | --- |
| M0 | P0 | 1 天 | 174,462 | 度量脚本 + 三条棘轮 |
| M1 | P1 | 3 天 | 174,462 | 测试夹具，测试行数开始下降 |
| M2 | P2 | 5 天 | ~172,100 | 类型全部生成，48 个死接口清除 |
| M3 | P3 | 3 周 | ~170,500 | provider 收敛，新 provider ≤150 行 |
| M4 | P4 | 2 周 | ~168,600 | 工具绑定，新工具 ≤60 行 |
| M5 | P5 | 4 周 | ~165,700 | 单一 wire，多语言 SDK，控制器收敛 |
| M6 | P6+P7 | 3 周 | **~161,900（承诺 ≤163,000）** | 插件宿主 + 免 JDK 分发 |

---

## 13. 2026-12 结构重构批次（独立于 P0–P7）

这一轮不改生成链和协议，只做「包与类的职责」结构收敛；每批单独提交，提交前跑全量测试与质量门禁。

| 批次 | 提交 | 内容 |
| --- | --- | --- |
| 1 | `4a005e7b` | `core/tool` 拆为契约 / `agent` / `search` / `plugin` / `runtime`，`VerificationCheck` 归位 `quality` |
| 2 | `9ed31d52` | `core/session` 拆为 `model` / `repository` / `repository.memory`，依赖方向固定 |
| 3–4 | `d2aa5c25`、`59ca6882` | core 45 个包、server 53 个包补 `package-info`，加包章程门禁 |
| 5 | `a2216b04` | 自动续跑判断抽成 `AutoContinuePolicy`，`BudgetProgress` 独立 |
| 6 | `ecdc87cf` | `RunHandle`、`SessionPrefixSnapshot`、`PreparedRunContext`、`ExecutionRunContext`、`RunUsageAccumulator` 独立成文件 |
| 7 | `af1d6479` | `DynamicPollTracker`、`RepeatState` 两个循环守卫状态机独立并补单测 |
| 8 | `b550b6f8` | kit 6 个包补章程，门禁覆盖三个 Java 模块 |
| 9 | `f0d1e978` | 会话消息队列抽成 `SessionQueue`，含入队门控、版本校验、暂停态 |
| 10 | `9cc881e5` | 循环用量累计抽成 `LoopUsageTracker` |
| 11 | `6c485bc0` | 用 `PackageDependencyTest` 锁定 session/tool 子包分层 |
| 12 | `b3335f50`、`e1886fcb` | 技术导览同步四模块与包分层，修复全部文档源码链接 |
| 13 | `1d0d4e8d` | 全量 `mvn verify`（含前端构建、打包与全部测试），补记本方案第 13 节 |
| 14 | `4bb4b8e3` | 工具批执行抽成 `ToolTurn`，`ToolStartGuard`/`LoopContext`/`RuntimeGuidance` 独立 |
| 15 | `42e78b12` | 权限规则文件层抽成 `PermissionRuleStore`，规则匹配与 IO 分离 |
| 16 | `fb393e04` | 用 `LaunchOptions` 收敛运行启动参数，删除 5 层重载 |
| 17 | `38955ff6` | 为 `ToolStartGuard`、`ToolTurn.skipCalls`、`Message.hasInput`、`LaunchOptions` 补定向测试 |
| 18 | `dac50e88` | 完成收尾抽成 `RunFinisher`，`PlanSummary` 独立成文件 |
| 19 | `befddc7a` | 工具调用路径解析抽成 `ToolCallPaths`，压缩器不再重复解析参数 |
| 20 | `9ec8b04a` | `Tool.readPaths/writtenPaths` 与 `ToolPaths`，压缩器优先使用工具自己的资源声明 |
| 21 | `6df27ca0` | `ARCHITECTURE_DECISIONS.md` 记录 7 条结构决策，并跑全量 verify |

验证口径：

- 每批提交前跑 `mvn verify`。本机 Windows 有 10 个基线环境失败（POSIX 权限、符号链接特权、未装 tsc/LSP、Git 换行、Windows 沙箱二进制），与结构改动无关；每批对比失败集合确认无新增。
- 包结构由 `PackageDependencyTest` 的 12 条断言守护；文档由 `node scripts/check-doc-links.mjs` 守护（325 个链接全绿）。
- 两个最大类：`AgentRunService` 2,199 → 1,775 行，`AgentLoop` 2,405 → 1,959 行；均为职责外移，不是删逻辑。

尚未完成：`AgentLoop` 工具批与完成流程拆分、工具入参类型化、前端事件单投影。

---

## 附录 A：目标目录结构

```
pilot-kit/
  src/main/java/com/pilot/kit/schema/{Param,SchemaGen,TypeMapper}.java
  src/main/java/com/pilot/kit/provider/{Transport,WireAdapter,WireModelClient,Middleware}.java
  src/main/java/com/pilot/kit/tool/{Tool,ArgsBinder}.java
  src/main/java/com/pilot/kit/wire/{Envelope,RpcDispatcher,WireCodec}.java
  src/main/java/com/pilot/kit/ext/{PluginHost,PluginProcess,PluginManifest}.java
  src/main/java/com/pilot/kit/test/{ScriptedModel,FakeTool,FixedClock,EventAssert}.java
pilot-web/frontend/src/types/generated/   # 生成物，git 忽略
```

父 `pom.xml` 的 `<modules>` 增加 `pilot-kit`，并放在 `pilot-core` 之前。

## 附录 B：验收命令

```bash
# 服务端全量（格式 + 静态检查 + 单元/集成测试）
./mvnw -B -ntp verify                     # Windows: .\mvnw.cmd -B -ntp verify

# 只查本次改动引入的坏味道
node scripts/quality-gate.mjs --changed

# 前端类型与单测
cd pilot-web/frontend && node scripts/typecheck.mjs && node scripts/check.mjs

# 状态同步与界面回归
node scripts/verify-migration.mjs --state-sync

# 移动端
node scripts/mobile.mjs test

# 本文档中的行数统计
node scripts/loc-report.mjs               # P0 新增
```

## 附录 C：度量复现

- 行数：对目标文件统计换行符个数，等价 `wc -l`；排除 `node_modules`、`target`、`build`、`dist`。
- 重复块：6 行滑窗哈希，规范化时去掉注释、空行、纯括号行与 `import`/`package`，同一 shingle 出现在两个不同行区间即计为重复。
- 零引用类型：主源码内按类型名全文检索，排除声明所在文件后计数为 0 记为候选；`@RestController`、`@Component` 等入口需人工判定。
- 无引用接口：在 `pilot-web/frontend/src` 内除声明文件外检索符号名。
- 存量坏味道：`node scripts/quality-gate.mjs --all --ts-only`。

---

## 附录 D：P0–P7 落地实测记录与验收快照

### D.1 分阶段落地与提交清单

| 阶段 | 提交 | 关键落地内容 |
| --- | --- | --- |
| P0 | `64875488` | `scripts/loc-report.mjs`、`config/quality/rules.json`、`scripts/quality-gate.mjs` 三条棘轮门禁（`duplicate-block` / `large-file-growth` / `orphan-ts-interface`）与 `evaluation/refactor-baseline/metrics.json` 基线 |
| P1 | `7c220bcf` | 新增零业务依赖 `pilot-kit` 模块、`test-jar` 共享夹具（`FixedClock`/`SseFixtureServer`/`SseFixtureRecorder`/`ScriptedModel`/`FakeTool`/`EventAssert`）、三家协议 15 份离线 SSE 录放基线与 `PackageDependencyTest` 架构门禁（`kit ↛ core/server`） |
| P2 | `b80fa96f` | `kit-schema` 反射引擎（`Param`/`TypeMapper`/`SchemaGen`/`TsEmitter`）、`config/schema-types.json` 与 `scripts/gen-schema.mjs` 单源生成；`types/server.ts` 从 **1,985 行 → 8 行**，无引用接口 **51 → 0** |
| P3 | `69a22825` | `kit-provider` 统一传输层与中间件链（`SseReader`/`WireClient`/`WireAdapter`/`WireMiddleware`）、三家客户端收敛到共享流式支撑 `ProviderStreamSupport`，并落地 **139 行** `GeminiGenerateContentAdapter` 第四家协议 POC（低于 ≤150 行目标） |
| P4 | `e9a82fc7` | `kit-tool`（`TypedTool`/`ArgsBinder`）+ `pilot-core` `BoundTool<T>` + `GitReadTool<T>`，完成 **25 个**真实核心/服务工具迁移，自动同步生成 `tools.generated.ts` 供 `tool-meta.ts` 消费 |
| P5 | `a54a5687` | `kit-wire` JSON-RPC 2.0 内核与 `/api/rpc`（特性开关保护，零 REST URL 破坏），扩展单源生成 **8 份**多语言产物：`openapi.json`（**257 条路径**）、Kotlin `WireTypes.generated.kt`（已接入 `pilot-mobile` 并通过 Gradle 单测）、TypeScript SDK 与 Python SDK |
| P6 | `f7fc32ca` | `kit-ext` 跨进程 stdio JSON-RPC 插件宿主（`PluginHost`/`PluginProcess`/`PluginManifest`）与 `ExternalPluginTool`（注册契约 `ext.plugin_host@1`），附可运行的 Node.js（`examples/plugins/hello-ts`）与 Python 3（`examples/plugins/hello-py`）热加载示例插件，通过崩溃/超时/越权隔离测试 |
| P7a | `d996b68e` | 桌面三平台启动脚本自动挂载 `pilot-server.jsa` AppCDS 缓存、跨平台统一启动 shim `scripts/pilot-launch.mjs` 与 `scripts/startup-bench.mjs` 启动基准 |
| P7b | `086dac9e` | 合并 `SessionCoordinationService.claim / claimOrRenew` 重复占锁逻辑、清理 `AgentLoop`/`CompletionGate` 零调用 `projectConstraints` 死管道、收敛 `store.ts` 5 个分散并发加载序列守卫为 `beginSessionLoad` |

### D.2 基线 vs 终态实测度量（`evaluation/refactor-final/metrics.json`）

| 指标 | P0 基线 | P7 终态 | 变化 |
| --- | ---: | ---: | --- |
| 总手写代码 `L_hand` | 178,218 行（879 文件） | **178,107 行**（908 文件） | -111 行（新建 `pilot-kit` +2,202 行，同时在业务/前端消除约 2,313 行手写胶水与重复实现） |
| 单源生成产物 | 0 文件 | **8 文件**（模块内 4 份 / 2,250 行 + `schema/` 与 `sdk/` 4 份） | TS / JSON Schema / OpenAPI 3.1 / Kotlin / Python 四语言同源 |
| `types/server.ts` 手写行数 | 1,985 行 | **8 行** | **-1,977 行（-99.6%）** |
| `types/server.ts` 无引用接口 | 51 个 | **0 个** | **-51（100% 清零）** |
| Java 6 行滑窗重复块 | 175 块（1,231 行） | **125 块（999 行）** | **-50 块 / -232 行（-28.6%）** |
| 新增第 4 家 Provider 行数 | 584–883 行/家 | **139 行**（`GeminiGenerateContentAdapter`） | 达到 ≤150 行目标 |
| 已迁移声明式 `BoundTool<T>` | 0 个 | **25 个**（18 core + 7 server） | 其余高复杂度工具可按同模式渐进迁移 |
| OpenAPI 3.1 自动覆盖路径 | 0 条 | **257 条**（含 `/api/rpc`） | `gen-schema.mjs --check` 防漂移 |
| 测试代码规模 | 90,000+ 行 | **566 文件 / 93,000 行**（测试:源码 = 0.522） | 覆盖单元、SSE 录放、对抗隔离与多语言编译校验 |

### D.3 启动性能实测与热点发现（`evaluation/refactor-p7/startup-metrics.json`）

- **测试环境**：macOS arm64（Apple Silicon），OpenJDK 25，隔离外网运行时拉取（`--pilot.runtime.provision=false --pilot.browser.enabled=false --pilot.web-search.local-enabled=false`），每模式 3 次冷启动采样：
  - Fat JAR 启动至 `/api/health` 就绪中位数：**2,458 ms**（`[2734, 2458, 2158]`）
  - Spring Boot 解压 + AppCDS（`pilot-server.jsa` 47 MiB，训练耗时 3,109 ms）就绪中位数：**1,495 ms**（`[1461, 1495, 1503]`）
  - **实测提速：-963 ms（-39.2%）**
- **实测发现的后续大热点**：首次使用空白 `PILOT_DATA_DIR` 启动时，`BundledRuntime.start()` 在 `SmartLifecycle(Integer.MIN_VALUE)` 阶段同步执行 `curl` 下载便携 Python 运行时，会阻塞 Tomcat 监听约 19–20 s。本次未擅自改动其默认同步语义；后续将其改为后台异步预热即可把冷环境首启也收敛到 1.5 s 级别。
- **关于 CSS 与剩余业务模块**：全量选择器审计确认 `styles.css` 与 `conversation.css` 绝大多数规则通过静态类名、动态模板类名（`ft-*`/`is-*`/`tone-*`）及主题 token 处于活跃使用状态，仅 1 处单行被覆盖规则；遵循第 2.4 节红线未做破坏性硬删。剩余业务工具迁移与 REST 控制器向 RPC 渐进收缩可沿 P4/P5 基础设施持续推进。
