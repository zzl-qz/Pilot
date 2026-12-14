# 助手消息块模型重构方案（已落地）

> 状态：**已完成全链路生产落地**（覆盖 `pilot-core`、`pilot-server`、`pilot-web`、`pilot-mobile`，通过单元测试、属性测试、跨端契约测试、Chromium/Electron E2E、Android Lint 与全仓库质量门禁）。
> 目标：把"助手回复 = 一条不断增长的扁平字符串，前端自己切块"改成"助手回复 = 有序的类型化块"，从结构上消掉渲染层切块这一类缺陷，同时为块级交互、搜索、导出、跨端一致打基础。
> 落地路线：一次性完成协议层 + 服务端物化 + Web 块视图与块级交互 + 移动端原生升级，同时保留 `pilot.events.blocks-enabled` 开关与双写兼容层，支持旧客户端平滑过渡。

---

## 1. 现状盘点

### 1.1 一次助手回复现在是怎么变成界面的

```
模型响应（content + tool_calls + reasoning）
        │  AgentLoop：中间轮（带工具调用）正文不推给界面，只提交最终轮
        ▼
assistant.preview（临时，不落库） ──┐
assistant.reasoning（临时，不落库） ─┤
assistant.delta（落库，最终正文）   ─┼──► 前端 reducer 拼回"回合"
tool.started / tool.completed      ─┤      ├─ reply.text / reply.preview
run.* / plan.* / usage             ─┘      ├─ commentaries[]
                                           ├─ thinking{}
                                           └─ tools[]
                                              │
                                              ▼
                                   Thread.tsx 渲染：正文 = text + preview，
                                   MarkdownBody 在"不断增长的字符串"上切块
```

关键事实：

| 事实 | 位置 |
| --- | --- |
| 生成侧**知道**块边界（content 与 tool_calls 是结构化的），但只把结论压成纯文本 | `pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java:673` 注释："带工具调用的正文属于中间轮次，不是给用户的答复；只提交最终轮正文"；中间轮正文仍进模型历史（`:682`），只是不推送为界面正文 |
| 落库的只有最终正文一条 `assistant.delta`（外加失败/部分交付时的补充文本） | `AgentLoop.java:756`、`:1046`、`:1054`、`:1218` |
| 临时预览与正文是两套东西：预览不落库，成功后补一条完整 delta | `pilot-core/src/main/java/com/pilot/core/event/AssistantPreview.java:5` |
| 预览事件带 `previewId/previewOffset` 去重；前端拼 `reply.text + reply.preview` | `pilot-web/frontend/src/thread-reducer.ts:610-641`、`components/Thread.tsx:656` |
| 搜索索引由 SQLite 触发器从 `events.payload` 的 `$.text` 建（`assistant.delta`/`run.started`/`run.steered`） | `pilot-server/src/main/java/com/pilot/server/store/SqliteStore.java:645-664` |
| 历史分页 `before/after/around` + SSE `/events`，事件按 `sequence` 重放 | `pilot-server/src/main/java/com/pilot/server/session/history/SessionHistoryController.java:70`、`:288` |
| 服务端导出读的是 `conversation_messages`（LLM 历史，扁平文本） | `pilot-server/src/main/java/com/pilot/server/session/SessionExport.java:98-107` |
| 前端另有一套导出（transcript.ts）与书签（`message_bookmarks` 存 sequence + preview） | `pilot-web/frontend/src/lib/transcript.ts`、`SqliteStore.java:642-644` |
| 移动端是原生 Compose，自己消费事件并渲染助手文本 | `pilot-mobile/transport/src/main/kotlin/com/pilot/mobile/transport/Conversation.kt`、`app/src/main/java/com/pilot/mobile/ui/MessageBody.kt` |
| 桌面端只是把 Web 包载入 | `pilot-desktop/main.mjs:445` |

### 1.2 现在的"块"是渲染层猜出来的

`TurnRow` 里其实已经有雏形：`reply`、`commentaries[]`、`thinking`、`tools[]`、`agents`、`stats`（`pilot-web/frontend/src/types/thread.ts:40-44`）。但它们是由多个事件**各自**拼出来的并排字段，而不是一个有序块序列：

- 正文与工具调用谁先谁后，靠 `tool.started` 时的"把当前正文搬进 commentaries"来推断；
- 中间轮（带工具调用）的正文不推给界面，只有最终正文可见；
- 正文内部的标题/列表/代码块边界，只能靠在字符串上反复解析来推断。

**这就是这类缺陷的根源**：边界信息在生成侧存在，在压缩成文本时丢失，最后让渲染器去猜。本轮补的契约与属性测试只能保证"猜错时不画错"，消除不了"猜"本身。

### 1.3 本轮已经加的安全网（保留，不因重构删除）

`markdown-stream.ts` 现在有：解析契约（块区间必须非空）、每帧三条不变量自检、失败整篇重建（`repairs`）、解析异常纯文本降级；`markdown-stream-invariants.test.mjs` 用"任意前缀 == 一次性解析"钉死。块模型落地后，这套东西可以缩到"单块内部"，但**不应该删光**——块内仍然是流式 Markdown。

---

## 2. 目标与非目标

### 2.1 目标

| 编号 | 目标 | 可验收信号 |
| --- | --- | --- |
| G1 | 助手消息 = 有序类型化块，块边界由装配层决定，渲染层不再切块 | 渲染层没有"从字符串推断块"的代码路径 |
| G2 | 装配结果可验证：任意事件分片/重连/重试下，块序列与一次性装配一致 | 装配层属性测试全绿 |
| G3 | 搜索、导出、书签、复制都以块为锚点，不受文本重排影响 | 同一会话不同入口得到相同块结构 |
| G4 | Web 与移动端看到同一套块结构（渲染能力可以不同） | 两端对同一事件的块序列做契约测试 |
| G5 | 兼容旧会话与旧客户端，升级不中断 | 兼容矩阵全部通过 |

### 2.2 非目标

- 不搬运 DeepSeek Harness 的代码或插件框架（其客户端包是 MIT，但组件依赖它自己的 slot/contract 体系，移植成本高于自建；只借鉴"块由装配层决定"这一条）。
- 不改模型接口：发给模型的仍然是扁平字符串，`conversation_messages` 仍是扁平文本。
- 不做"内容去重"来掩盖模型复读：块模型不能把合法重复行（表格、分隔线、清单）当异常。
- 不追求旧会话完美还原历史块边界：旧会话能正确显示即可。
- 不承诺消灭"块内 Markdown 的流式渲染"：`text` 块仍然逐字增长、可能停在半行或未闭合围栏，块内仍需增量渲染与本轮那套不变量测试。

---

## 3. 目标模型

### 3.1 领域模型

```ts
type AssistantBlockKind = 'text' | 'reasoning' | 'tool';

interface AssistantBlock {
  blockId: string;        // 稳定 id，重试/重连不变
  ordinal: number;        // 回合内顺序，从 0 开始
  kind: AssistantBlockKind;
  revision: number;       // 每次内容变化 +1，用于幂等与重连对齐
  settled: boolean;       // 是否已定稿（不再增长）
  text?: string;          // text/reasoning 的正文（settled 时为全文）
  toolCall?: { callId: string; name: string; args: string; status: string; body?: string };
  provenance?: 'streamed' | 'reconstructed'; // 旧会话适配出来的块
}
```

- `reasoning` 与 `tool` 也进块序列，因为它们在界面上本来就是与正文交错出现的；现有 `thinking`/`tools` 字段在过渡期保留为派生值。
- `blockId` 由装配器确定性生成（`runId + attempt + ordinal`），重连、重放、重复投递都能得到同一个 id；重试换 attempt，旧块不被覆盖。
- 一次模型响应里的 `content` 是**一个** `text` 块；出现 tool_calls 时，当前块定稿，下一段 content 开新块。
- 长度截断续写：同一块继续追加（不新开块），因为模型是在续写同一段话。
- 复读中止/重试：中止的草稿块标记 `settled=false` 并丢弃（保留事件用于审计），重试产生新块。

### 3.2 装配规则（唯一真源）

装配层的输入只有两类：

1. **模型响应**（一次请求一把）：`content`、`toolCalls`、`reasoning`、`finishReason`；
2. **运行事件**：`tool.started/completed`、`run.continued/retrying`、取消与压缩。

规则表：

| 输入 | 装配动作 |
| --- | --- |
| 响应含 content、无 tool_calls | 追加/定稿当前 `text` 块 |
| 响应含 content + tool_calls | 当前 `text` 块定稿 → 插入 `tool` 块 → 后续 content 开新 `text` 块 |
| `finishReason=LENGTH` 后继续 | 同一 `text` 块继续追加 |
| 复读中止 / 请求重试 | 当前块作废（`settled=false` 保留审计），重试从新块开始 |
| reasoning 增量 | 同一个 `reasoning` 块追加，正文出现后定稿 |
| 事件重复投递 / 断线重连 | 按 `(blockId, revision)` 幂等：旧 revision 丢弃 |

**这是整个方案最需要被证明的部分**：装配层必须有属性测试，断言"任意分片/重放/重试 → 块序列一致"。

### 3.3 事件协议 v2

原则：**新增类型，不改老类型语义**；老客户端忽略未知类型（现有 reducer 的 `default` 分支已经是这样，`thread-reducer.ts:1021`）。

建议新增两个事件：

| 事件 | 落库 | 载荷 | 用途 |
| --- | --- | --- | --- |
| `assistant.block` | 是 | `{ blockId, ordinal, kind, revision, delta?, text?, toolCall?, settled }` | 块增量与定稿；`settled=true` 时带全文 |
| `assistant.block.preview` | 否（临时） | `{ blockId, ordinal, kind, revision, delta }` | 当前块的实时打字，替代 `assistant.preview` |

- 为什么增量而不是每帧全文：事件体积与 SSE 带宽；重连靠 `LiveOutputCache` 快照补齐（把现有 `text/reasoning` 快照换成 blocks 快照）。
- 为什么 `settled=true` 时带全文：搜索/导出/书签只需要定稿块，避免从增量拼全文。
- 实现注意：预览聚合器与 `LiveOutputCache` 目前按 `AssistantPreview`/`AssistantReasoning` 分类（`pilot-core/.../session/SessionEventTransport.java:68-88`、`LiveOutputCache.java:76-79`），新增块预览类型时必须同步扩展，否则会落进错误的分支。
- 过渡期**同时**继续发 `assistant.delta`（双写），保证旧前端、旧移动端、旧书签逻辑不受影响。
- 旧客户端对未知类型的处理已核实：Web 端落进 `default` 分支忽略（`pilot-web/frontend/src/thread-reducer.ts:1021`）；移动端 `when` 没有 `else`，未知类型不渲染，但会推进 cursor（`Conversation.kt:76`）。临时预览事件复用"当前已落库序号"（`SessionService.java:198-212` 的 `latestSequence`），所以 cursor 推进是安全的，不会跳过后续持久事件。
- `EventEnvelope.version` 已存在（`pilot-core/.../event/EventEnvelope.java`），客户端按版本决定解析方式。

### 3.4 持久化

推荐：**events 仍是唯一真源**，另建一张物化表服务搜索/导出/书签：

```sql
CREATE TABLE assistant_blocks (
  session_id TEXT NOT NULL,
  run_id     TEXT NOT NULL,
  block_id   TEXT NOT NULL,
  ordinal    INTEGER NOT NULL,
  kind       TEXT NOT NULL,
  revision   INTEGER NOT NULL,
  text       TEXT NOT NULL,
  tool_json  TEXT,
  settled    INTEGER NOT NULL,
  updated_at TEXT NOT NULL,
  PRIMARY KEY (session_id, block_id)
);
CREATE INDEX assistant_blocks_run ON assistant_blocks(session_id, run_id, ordinal);
```

- 只在块**定稿**时写入（不是每个增量），避免写放大；
- 历史分页仍然走 events，物化表只做投影/索引/锚点；
- `conversation_messages` 不动（模型接口需要扁平文本），但要加一致性校验：块文本拼接 == 对应 assistant 消息文本（测试里断言）。

### 3.5 Web 前端

| 改动点 | 做法 |
| --- | --- |
| reducer | `TurnRow.blocks: AssistantBlock[]`；`reply/thinking/tools` 在过渡期改为派生（getter 或 selector），避免一次性改所有消费者 |
| 渲染 | `Thread` 按块渲染：`text` → `MarkdownBody`（单块内增量），`reasoning` → 思考块，`tool` → 工具卡 |
| MarkdownBody | 只处理单块文本，跨块 `head/resume` 逻辑可以删除或缩到块内；现有不变量测试保留 |
| 分组/折叠 | 过程折叠、连续回合合并（`lib/thread-display.ts`）改为按块类型判断，不再靠"有没有正文" |
| 锚点 | 搜索命中、书签、导航刻度改用 `blockId`（旧 `sequence` 保留映射） |
| 块级操作 | 复制/重试/引用按块提供入口（本次可只做复制，重试/引用留到后续） |

### 3.6 移动端

移动端有独立的 `Conversation.kt`（事件 → 行）与 `MessageBody.kt`（简易 Markdown 子集）。

- 阶段一：只做**兼容**——继续吃 `assistant.delta`，不改 UI；
- 阶段二：`Conversation` 增加 blocks，`MessageBody` 按块渲染（复用现有行结构，成本低）；
- 约束：在旧版移动端占比降下来之前，服务端不能停发 `assistant.delta`。

### 3.7 桌面端

加载同一 Web 包，无需单独改动；只需保证打包产物跟随后端协议版本。

---

## 4. 迁移路线

### 4.1 分阶段

| 阶段 | 内容 | 人日 | 可独立上线 | 回滚 |
| --- | --- | --- | --- | --- |
| P0 | 契约冻结：块模型、事件 schema、开关、兼容策略；只加类型与测试骨架 | 1–2 | 是（纯新增） | 关开关 |
| P1 | 服务端装配 + 双写；Web 双读 + 按块渲染 | 4–6 | 是 | 关开关回到 v1 |
| P2 | 搜索/导出/书签/移动端兼容适配 | 3–5 | 是 | 旧的搜索触发器保留 |
| P3 | 关闭 v1 delta、旧会话适配、删除双写与跨块 reconcile | 2–3 | 是 | 保留一个版本的开关 |
| — | 测试与缓冲 | 3–4 | — | — |

合计约 **13–20 人日**（不含移动端 UI 升级；含则 +2–3 天）。

### 4.2 兼容矩阵

| 服务端 | 前端 | 行为 |
| --- | --- | --- |
| 新（双写） | 旧 | 只认 `assistant.delta`，与今天完全一致 |
| 新（双写） | 新 | 优先 blocks，缺块时回退 delta（适配器） |
| 旧 | 新 | 适配器把 delta 组装成单个 `text` 块，`provenance=reconstructed` |
| 新（P3 后） | 旧 | **不支持**：P3 的前提是旧客户端占比达标，否则不执行 |
| 新/旧 | 旧移动端 | 同"旧前端"；P3 前不受影响 |

### 4.3 旧会话

- 不做离线回填（收益低、风险高）；
- 适配器规则：一条 `assistant.delta` → 一个 `text` 块；遇到 `tool.started` 时切开（与今天 commentaries 的切分规则一致），保证旧会话的显示与现在**完全一样**；
- 适配结果标记 `provenance=reconstructed`，方便统计与排查。

### 4.4 数据与开关

- 开关粒度：全局（服务端配置）+ 每会话覆盖（便于灰度）；
- 灰度顺序：内部会话 → 新会话 → 全量新会话 → 旧会话（只读适配）；
- 监控指标：`blocks_per_turn`、`assembly_repairs`、`unknown_event_count`、`dual_write_mismatch`、SSE 平均事件体积。

---

## 5. 测试计划

| 层 | 测试 | 目的 |
| --- | --- | --- |
| 装配 | 属性测试：随机事件序列（分片、重复投递、重连、重试、截断续写、工具交错）→ 与一次性装配一致 | 钉死 G2 |
| 装配 | 不变量：块文本按序拼接 == 该回合 assistant 全文；块不得重叠/跳号 | 不丢不重 |
| 协议 | schema 测试 + 未知字段/未知类型的向前兼容 | 新旧互操作 |
| 前端 | reducer 单测：blocks 与派生字段一致；旧 delta 适配器 | 过渡期一致性 |
| 渲染 | 每块渲染 == 单块一次性解析（复用本轮 `markdown-stream-invariants` 思路，范围缩到块内） | 防渲染回归 |
| 搜索 | 新旧索引对比：同一会话在两种实现下命中的 sequence/blockId 对齐 | G3 |
| 导出 | 服务端与前端两套导出对同一会话产出一致 | 消除双实现漂移 |
| E2E | 断线重连、历史分页、书签跳转、复制、移动端 | 回归 |
| 性能 | 1000 块/10 万字符会话的渲染帧时间、SSE 体积、DB 增长 | 预算 |

**风险提示**：把"渲染层切块 bug"换成"装配层切块 bug"是这次最大的坑。所以装配层必须和渲染层一样有属性测试，且测试要覆盖"重试/截断/压缩"这些真实边界。

---

## 6. 性能与容量预估

| 项 | 现状 | 目标模型 | 备注 |
| --- | --- | --- | --- |
| 事件体积 | 每条 delta 全量增量 | 块增量 + 定稿全文 | 与现在同量级；定稿全文只在每块一条 |
| SSE 频率 | 预览约 50–100ms/次 | 不变 | 块预览可合并 |
| DB 写入 | events 追加 | + 定稿块写入（每块 1 行） | 写放大 < 5% |
| 搜索索引 | 索引 delta 文本 | 索引定稿块文本 | 索引更干净、可去重 |
| 前端渲染 | 整条消息一个 MarkdownBody | 每块一个组件（memo） | 长会话首屏更快，块级 diff 更小 |

---

## 7. 风险清单

| 风险 | 影响 | 缓解 |
| --- | --- | --- |
| 双写期 blocks 与 delta 不一致 | 新旧客户端看到不同内容 | 一致性校验 + 监控 + 以 blocks 为准的开关 |
| 搜索索引切换遗漏 | 搜不到历史 | 双索引期 + 对比测试 + 重建脚本 |
| 书签锚点从 sequence 改 blockId | 旧书签失效 | 保留 sequence 映射，旧书签按 sequence 定位到块 |
| 旧移动端版本长期不升级 | P3 无法执行 | 版本占比门槛 + 服务端继续发 delta |
| 装配器覆盖不到的工具/压缩边界 | 块错位 | 属性测试覆盖真实事件流（用录制会话回放） |
| 迁移期代码两套路径并存 | 维护成本、易漂移 | 开关集中、适配器单一入口、P3 后删除旧路径 |
| 历史会话块边界不准确 | 与现在显示不一致 | 适配器严格复刻今天的切分规则 |

---

## 8. 已拍板的架构决策与落地结果

以下 7 项决策均按成熟产品标准完成设计与生产落地：

1. **端到端协议块 + 双写开关（`pilot.events.blocks-enabled`，默认 `true`）**：完整落地 `assistant.block`、`assistant.block.preview` 与 `stream.preview.blocks`，支持全局配置与按会话灰度覆盖（`AssistantBlockControl`），同步保留 `assistant.delta` / `assistant.preview` 双写以保障旧客户端平滑过渡。
2. **物化 `assistant_blocks` 表 + 同事务写入**：SQLite 升级至 `schema_version = 7`，在 `JdbcSessionRepository.appendOnce` 同一事务中原子物化定稿块；扩展 FTS5 触发器优先索引定稿文本块并去重双写 `assistant.delta`，`message_bookmarks` 增加 `block_id` 列支持块级书签与直达跳转。
3. **统一有序块序列（`reasoning` / `text` / `tool`）**：`text` 块显式区分 `phase = "commentary" | "final"`，`reasoning` 与 `tool` 纳入同一 `ordinal` 序列，保留 `reply`/`commentaries`/`thinking`/`tools` 派生字段避免一次性破坏所有既有消费者。
4. **旧会话不回填，运行时统一适配**：对无原生块事件的历史会话按既定切分规则在运行时重建有序块并标注 `provenance = "reconstructed"`，零风险升级存量 SQLite 数据库。
5. **协议版本协商（v2/v3）+ 移动端原生升级**：旧客户端（`protocol < 3`）由服务端 `SessionHistoryController` 自动过滤 `assistant.block.preview` 并裁剪 `stream.preview.blocks`，防止旧版客户端 `historyEvents[sequence]` 被临时事件覆盖；Web 与 `pilot-mobile` 同步升级至 `protocol=3`，Android Compose 原生消费块模型渲染思考、过程说明、工具与正文。
6. **块级交互范围**：Web 端落地单块复制（双通道跨平台剪贴板）、引用块到输入框、收藏块到书签（`PUT/DELETE /api/library/{session}/bookmarks/blocks/{blockId}`）及搜索命中按 `blockId` 精准直达高亮（`[data-block-id]`，兼容旧 `sequence` 锚点）。
7. **下线 v1 delta 门槛与可观测性**：`/stream-metrics` 已输出 `blocks` 指标（`emittedBlocks`、`previewFrames`、`dualWriteMismatches` 等），待旧移动端占比降至目标阈值且双写零漂移后再在后续版本执行 P3 清理。

### 8.1 核心落地模块索引

| 模块 | 关键改动 |
| --- | --- |
| `pilot-core` | `com.pilot.core.block.*`（纯数据结构 `AssistantBlock`、`AssistantBlockKind`、`AssistantBlockPhase`、`AssistantBlockToolCall`）、`com.pilot.core.block.assembly.*`（`AssistantBlockAssembler`、`AssistantBlockReducer`）、`AssistantBlockEvent`/`AssistantBlockPreview`、`BlockPreviewAggregator`、`LiveOutput`/`LiveOutputCache`、`SessionEventTransport`、`AgentLoop` |
| `pilot-server` | `config.AssistantBlockControl`、`store.AssistantBlockStore`、`SqliteStore`（v7 schema + FTS5 触发器与 `message_search_v2` 迁移）、`JdbcSessionRepository`、`EventCodec`、`AgentRunService`、`SessionHistoryController`（protocol=3 协商与 `compactTools` 块压缩）、`MessageLibrary`/`MessageLibraryController`、`SessionExport` |
| `pilot-web` | `src/lib/assistant-blocks.ts`（幂等归约、O(1) 增量派生同步、旧会话适配器、跨页合并与渲染分组）、`src/thread-reducer.ts`、`src/store/streams.ts`（`protocol=3`）、`src/components/thread/AssistantBlocks.tsx`、`Thread.tsx`、`ThreadNavigator.tsx`、`MessageSearch.tsx`、`src/lib/transcript.ts` |
| `pilot-mobile` | `transport/.../Conversation.kt`（原生块归约与双写去重）、`app/.../PilotViewModel.kt`（`protocol=3` + 临时块过滤）、`app/.../ui/TaskScreens.kt`（commentary / reasoning 块渲染） |
| 自动化验证 | `AssistantBlockAssemblerPropertyTest`、`AssistantBlockAdversarialTest`、`LiveOutputBlockTest`、`AssistantBlockServerIntegrationTest`、`AssistantBlockServerAdversarialTest`、`SessionEventHttpTest`、`AssistantBlockContractTest` & `AssistantBlockAdversarialTest`（Kotlin）、`assistant-blocks.test.mjs` & `assistant-blocks-adversarial.test.mjs`（属性 + 跨端契约 + 对抗 + 1000 块/10 万字符性能 ~57–67ms）、`assistant-blocks-smoke.mjs` & `assistant-blocks-adversarial-smoke.mjs`（Chromium + Electron E2E） |

---

## 附录 A：与 DeepSeek Harness 的对照

已核实（从其发行包中读取）：

- 助手内容建模为 `AssistantBlock[]`（`text` / `reasoning` / `tool-call` 等 kind），`AssistantMarkdown` 的入参就是 `blocks`，逐块渲染；
- 块由 `dsh-client-ui-conversation` 这一层的会话装配器产生（事件注册、节点定义、分组、快照）；
- 其客户端包 LICENSE 为 MIT（`Copyright (c) 2026 DeepSeek`），可以合法借鉴，但组件依赖其 `PropsRenderSlots`、`ChatNodeOwnerProps`、`useDisclosure` 等自有契约，直接移植等于引入整套插件框架。

本方案借鉴的是**数据模型与职责划分**，不复制其代码与框架。

## 附录 B：如果只做前端块视图（不做协议）

范围：只在 `pilot-web/frontend` 里，把 `reply/commentaries/thinking/tools` 归一成 `blocks[]`，`Thread` 按块渲染。不动服务端、不动事件、不动移动端。

- 收益：块级渲染、块级操作入口、MarkdownBody 缩到单块；渲染层不再需要跨块 reconcile。
- 拿不到：搜索/导出/书签/移动端仍然按扁平文本；块边界仍由前端从事件推断（只是推断集中在一处）；工具轮正文依旧不入库。
- 成本：3–5 人日，风险低，随时可回滚。
- 建议：如果 P1 暂缓，先做这一层；它也是 P1 的前置（前端 blocks 结构可以直接复用）。

## 附录 C：评审时建议重点看的三个点

1. **装配规则的完备性**（3.2 表）：重试、截断续写、压缩、并发子 Agent 这几条是否都覆盖到了。
2. **双写与回退的边界**（4.2 矩阵）：能否保证任意新旧组合下用户看到的内容一致。
3. **搜索/书签锚点迁移**（3.4、4.1 P2）：这是唯一会改动既有用户数据的地方，需要单独评审。
