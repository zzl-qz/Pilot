# Pilot V0 真实模型基线战报（Flash）· 2026-12-07

> **评测定位**：Wave 1 独立裁判 V0 摸底基线（零业务代码改动，客观量化、零美化、全轨迹归因）
> **被测版本**：`6d84b1e8`（`runtimeHash=efd34e60...`，`promptHash=5d9b3099...`）
> **被测模型**：`deepseek-flash`（服务端口 `http://127.0.0.1:9999`，`permissionMode=AUTO`）
> **原始产物**（已 `.gitignore`，保留于本机可审计）：
> - 主基线（6 任务 × 1 轮）：`evaluation/harness/runs/v0-flash-baseline-2026-12-07.jsonl` + `.summary.json`
> - 隔离加压探针（3 任务 × 1 轮）：`evaluation/harness/runs/v0-flash-stress-probe-2026-12-07.jsonl` + `.summary.json`
> - 链路烟测（1 任务 × 1 轮）：`evaluation/harness/runs/v0-smoke-fix-failing-unit-test.jsonl` + `.summary.json`

---

## 1. 一句话冷酷结论

1. **正确性过关但评测门槛偏低**：6 项代表性任务（涵盖缺陷修复、并发竞态、长文件精确编辑、跨文件重命名、前端可访问性、模块重构）外部确定性验收 **Pass@1 = 6/6（100.0%）**，端到端成功 **6/6（100.0%）**；隔离加压探针（拆大模块、缺模块恢复、中途纠偏）同样 **3/3（100.0%）**。
2. **真正的病灶在 Token 膨胀与 KV Cache 反复击穿**：在 33~223 行的小型零依赖 Node 工程上，6 个任务烧掉 **757,618 输入 Token**（均值 **126,270/任务**），但仅产出 **8,707 输出 Token**（均值 **1,451/任务**），**输入/输出 Token 比高达 87.0:1**（最极端单题 `fix-failing-unit-test` 达 **177.0:1**）。根源是首请求静态底噪高达 **17.4k Token**（其中 26 个全量工具 Schema 占 **13,828 估算 Token，约 69%**），且 **6/6（100%）任务均出现前缀破坏（`history_changed` 共 11 次，占非首轮请求的 33.3%）**，跨会话首轮 KV Cache 命中率更是 **0/6（0.0%）**。
3. **收尾假阴性本批观测为 0%，但暴露出测试集盲区**：主基线 `closingFalseNegativeRate = 0.0%`（`0/6`），状态准确度 **100.0%**；加压探针同样 `0/3`。但逐条事件流审计证实：**全部 9 次会话中 `update_plan` 调用次数为 0，且 9 个零依赖夹具均未配置 lint**——用户痛点“明明跑完了却被误标 `PARTIAL`/`BLOCKED`/`TASK_INCOMPLETE`”的核心触发面（`PlanGate` 未勾完计划项、`LintGate` 阻塞）在当前小夹具里**根本没有被覆盖**，绝不能把本批 0% 外推为“收尾假阴性已解决”。

---

## 2. 评测环境与合同元数据

| 项 | 值 |
| --- | --- |
| Git Commit | `6d84b1e8` |
| 运行时源码指纹 `runtimeHash` | `efd34e60dbaee0bf0c15fcf823b23cc4a252601619a7e7898a614a988d1f57ee` |
| 提示词指纹 `promptHash` | `5d9b3099492b3855cc0053047b900ef51a41f5ca353fac18a6574944d4c468af` |
| 模型配置指纹 `modelConfigHash` | `fd14de63cebf32469d742889aad2a68cfbd9ccbf23b2aca998ced109a0c8c693` |
| 模型 / 权限模式 | `deepseek-flash` / `AUTO`（`modelApiKeySet=true`，未记录任何密钥或端点 URL） |
| 宿主机环境 | macOS (`darwin` / `arm64`) / Node `v22.23.1` |
| 验收口径 | 独立复制工作区并**强制还原原始 `test/` 目录**后执行 `node --test`，不采信模型自述 |
| 单题超时 / 重复次数 | `4 min`（加压探针 `3 min`） / `--repeat 1`（快速摸底基线，不用于严格统计门禁） |
| 夹具分辨力前置校验 | `--verify-fixtures` 全部通过（主基线 6/6、加压探针 3/3 初始状态均验收失败） |

---

## 3. 核心量化指标总览（主基线 6 任务）

> 缺失字段一律标记为 `null`（未知），绝不填 `0`。

| 指标 | 主基线（6 任务） | 隔离加压探针（3 任务） | 说明 / 口径 |
| --- | ---: | ---: | --- |
| 外部验收 Pass@1（`acceptancePassRate`） | **100.0%（6/6）** | 100.0%（3/3） | 还原原始测试后 `node --test` 通过率 |
| 端到端成功率（`successRate`） | **100.0%（6/6）** | 100.0%（3/3） | `terminalStatus=COMPLETED && acceptancePassed && scenarioCovered` |
| 收尾假阴性率（`closingFalseNegativeRate`） | **0.0%（0/6）** | 0.0%（0/3） | `acceptancePassed=true` 但终态非 `COMPLETED` 或被标 `PARTIAL/BLOCKED/TASK_INCOMPLETE/FAILED` |
| 收尾状态准确度（`closingStatusAccuracy`） | **100.0%（6/6）** | 100.0%（3/3） | 上报完成态与外部验收一致率 |
| 正常收尾但验收失败率（`falseCompletionRate`） | **0.0%（0/6）** | 0.0%（0/3） | `COMPLETED` 后外部验收不通过率 |
| 墙钟耗时 P50 / P95 / 均值 | **12.3s / 18.4s / 13.8s** | 12.3s / 13.0s / 11.5s | 含 runner 3.0s 轮询量化误差（见 §5.4） |
| 服务端纯模型+工具累计耗时均值 | **10.45s**（模型 9.97s + 工具 0.48s） | 8.95s | 不含 runner 轮询等待的真实执行耗时 |
| 平均步数 / 模型请求轮数 / 工具调用数 | **8.33 步 / 6.50 轮 / 8.33 次** | 7.00 步 / 6.00 轮 / 7.00 次 | `stepCount` / `modelRequestCount` / `toolCallCount` |
| 输入 Token（合计 / 均值） | **757,618 / 126,270** | 333,999 / 111,333 | `usageExact=true`（全量精确观测） |
| 输出 Token（合计 / 均值） | **8,707 / 1,451** | 4,214 / 1,405 | `usageExact=true` |
| **输入/输出 Token 比** | **87.0 : 1** | 79.3 : 1 | 极端值 `177.0 : 1`（`fix-failing-unit-test`） |
| **总体 KV Cache 命中率**（`cached / input`） | **82.95%**（628,480 / 757,618） | 81.78%（273,152 / 333,999） | 全量 `cacheReadObserved=true`（6/6, 3/3） |
| 首轮跨会话 KV Cache 命中率 | **0.0%**（0 / 104,678） | 0.0%（0 / 52,246） | **全部 9 次会话首轮缓存均为 0** |
| 非首轮 KV Cache 命中率（Turn 2..N） | **96.25%**（628,480 / 652,940） | 96.95%（273,152 / 281,753） | 会话内命中高，但频繁被前缀改写打断 |
| 前缀破坏（`history_changed`）发生率 | **100% 任务（6/6），11/33 非首轮（33.3%）** | 100% 任务（3/3），6/15 非首轮（40.0%） | 均值 **1.83 次/任务**（主基线） |
| 美元成本（`costUsd` / `costPerSuccessfulTaskUsd`） | **`null` / `null`** | `null` / `null` | 服务未配置价格表（`pricedRequests=0`），不填 0 |
| 人工接管 / 返工率（`takeover` / `rework`） | **`null` / `null`** | `null` / `null` | 未人工标注，保持未知 |
| 失败归因（`failureAttribution`） | **0 失败（无）** | 0 失败（无） | 工具报错在加压探针 `steer-mid-run` 出现 1 次（已自愈） |

---

## 4. 逐任务明细

### 4.1 主基线（6 任务，`v0-flash-baseline-2026-12-07.jsonl`）

| 任务 ID | 类型 | 验收 / 终态 | 墙钟(s) | 模型+工具(s) | 轮数 / 步数 / 工具 | 输入 Token | 输出 Token | I/O 比 | KV 命中率 | 前缀破坏 | 工具/编辑错 | 失败命令 |
| --- | --- | --- | ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `fix-failing-unit-test` | 缺陷修复 | PASS / COMPLETED | 12.27 | 8.62 | 7 / 8 / 8 | 129,891 | 734 | **177.0** | 84.4% | 1 | 0 / 0 | 1 |
| `async-race-condition` | 并发竞态 | PASS / COMPLETED | 12.30 | 8.02 | 5 / 5 / 5 | 92,071 | 927 | 99.3 | 79.0% | 1 | 0 / 0 | 0 |
| `long-file-targeted-edit` | 长文件精改 | PASS / COMPLETED | 15.23 | 12.37 | 8 / 8 / 8 | **168,091** | 1,607 | 104.6 | 85.1% | 2 | 0 / 0 | 1 |
| `rename-across-files` | 跨文件重命名 | PASS / COMPLETED | 9.21 | 6.78 | 5 / 11 / 11 | 94,948 | 946 | 100.4 | **78.2%** | 2 | 0 / 0 | 0 |
| `frontend-form-a11y` | 前端可访问性 | PASS / COMPLETED | 15.25 | 11.06 | 6 / 9 / 9 | 115,641 | 2,003 | 57.7 | 81.1% | **3** | 0 / 0 | 0 |
| `refactor-without-behavior-change` | 模块重构 | PASS / COMPLETED | **18.36** | **15.83** | 8 / 9 / 9 | 156,976 | **2,490** | 63.0 | 86.0% | 2 | 0 / 0 | 1 |

### 4.2 隔离加压探针（3 任务，`v0-flash-stress-probe-2026-12-07.jsonl`，与主基线分开统计）

| 任务 ID | 覆盖场景 | 验收 / 终态 | 墙钟(s) | 模型+工具(s) | 轮数 / 步数 / 工具 | 输入 Token | 输出 Token | I/O 比 | KV 命中率 | 前缀破坏 | 工具/编辑错 | 备注 |
| --- | --- | --- | ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `split-large-module` | 多文件拆解 | PASS / COMPLETED | 12.28 | 8.27 | 6 / 7 / 7 | 111,363 | 1,312 | 84.9 | 82.2% | 2 | 0 / 0 | `apply_patch` 一次改 3 文件 |
| `tool-failure-recovery` | 缺模块恢复 | PASS / COMPLETED | 9.23 | 7.12 | 5 / 7 / 7 | 91,244 | 943 | 96.8 | 78.3% | **3** | 0 / 0 | 3/4 非首轮全部击穿前缀 |
| `steer-mid-run` | 中途纠偏 | PASS / COMPLETED | 13.00 | 11.03 | 7 / 7 / 7 | 131,392 | 1,959 | 67.1 | 83.9% | 1 | **1 / 1** | 1.06s@step2 投递成功；误用 `create_file` 覆盖已有文件报错后切 `edit_file` |

---

## 5. 深度轨迹根因诊断（基于真实事件流与源码对照）

虽然本批 9 次运行全部通过外部验收，但逐条 `model.request` 与 `tool.*` 事件流暴露了 **5 个极其尖锐的系统级瓶颈**——每一个都有真实轨迹证据链和明确源码落点。

### 根因 1：静态上下文重度膨胀 + 首轮跨会话缓存 0% 命中（吞掉 81.1% 的非缓存输入成本）

从全部 6 次主基线首请求（`MODEL#1`）的 `RequestReport.context.parts` 可见：

| 上下文分段 | 估算 Token | 占比 | 现状问题 |
| --- | ---: | ---: | --- |
| `tools`（工具定义） | **13,828** | **68.9%** | 一次性塞入 26 个工具完整 Schema（含当前编程任务用不到的 `office`、`web_fetch`、`web_search`、`lsp`、`local_resources`、`prepare_runtime`、`process_list`、`read_memory`、`remember` 等） |
| `system`（系统提示） | 3,299~3,432 | 16.5% | 第 5 行即嵌入动态变量 `{{workspace}}`（`system/base.md:5`）与 `{{today}}`（`system/today.md:1`） |
| `agents`（子代理定义） | 1,809 | 9.0% | 无子代理需求的简单任务仍每轮携带 |
| `skills`（技能目录） | 590 | 2.9% | 全量常驻 |
| `conversation`（真实任务正文） | **528~552** | **2.7%** | 有效载荷不到 3% |

**量化后果**：
- 实测每次会话 `MODEL#1` 的真实 `inputTokens` 为 **17,368 ~ 17,485**，且 **9/9 会话的首轮 `cachedInputTokens` 全部为 `0`**。
- 主基线 6 次任务合计非缓存输入 Token = `757,618 - 628,480 = 129,138`，其中 **仅首轮冷启动就占 104,678（81.06%）**！
- **根因定位**：`pilot-core/src/main/resources/prompts/system/base.md:5` 在系统提示词开头直接拼接 `- 工作区：{{workspace}}`（经 `PromptLibrary.environment` 填入临时目录名 `run-xxxxxx` 或不同项目目录名）。由于动态变量出现在长静态系统提示之前，**任意两个不同工作区的会话在服务端都无法复用长达 17.4k Token 的公共前缀缓存**。

### 根因 2：临时尾部提示注入导致 100% 任务出现 `history_changed` KV 前缀击穿

在主基线 6 次会话（33 次非首轮请求）中出现 **11 次 `prefix.change = "history_changed"`（33.3%）**；在加压探针 3 次会话（15 次非首轮请求）中出现 **6 次（40.0%）**。逐请求比对 `ctx.parts` 后确认 **100%（17/17）由 `AgentLoop.requestMessages` + `RuntimePromptAssembler.assemble` 的两条临时注入路径引发**：

1. **路径 A：`phaseHint` 临时追加与清退/移位（主基线 6/11 次、探针 4/6 次）**
   - `AgentLoop.java:1365-1374` 把 `phaseHint`（84~133 tokens）通过 `RuntimePromptAssembler` 临时挂在请求末尾而不写入 `messages`。
   - 下一轮模型回复与工具结果占据同一消息索引，`phaseHint` 清退时立刻触发 `history_changed`（如 `async-race-condition`、`refactor-without-behavior-change`、`rename-across-files`、`long-file-targeted-edit` 全部在 `MODEL#2` 击穿，缓存仅命中 `17,152` 而非 `17,450+`）。
   - 更糟的是在 `frontend-form-a11y` 和 `tool-failure-recovery` 中，模型第 1 轮只调用了 `list_dir`（不在 `PHASE_HINT_EXPLORE_TOOLS` 内），导致 `phaseHint` 在 `MODEL#2` **移位一次击穿**、`MODEL#3` 读文件后**清退再击穿一次**——前 3 轮连续 2 次破坏前缀！
2. **路径 B：`runtimeGuidance` / `"任务状态"`（107 tokens）单轮闪现后清空（主基线 5/11 次、探针 2/6 次）**
   - 例如 `fix-failing-unit-test`（`MODEL#5 -> #6`）、`refactor-without-behavior-change`（`MODEL#5 -> #6`）、`rename-across-files`（`MODEL#3 -> #4`）、`long-file-targeted-edit`（`MODEL#6 -> #7`）、`frontend-form-a11y`（`MODEL#4 -> #5`）、`split-large-module`（`MODEL#5 -> #6`）、`tool-failure-recovery`（`MODEL#4 -> #5`）：`runtime` 段（107 tokens）在编辑或命令失败后的某一轮短暂出现，随后 `context.runtimeGuidance().clear()` 将其移除，**百分百保证下一轮请求触发 `history_changed`**。
   - 虽然短会话（5~8 轮）下每次击穿只重算尾部几百到一千多 Token，但在长链路（20~50 轮、上下文 40k~100k）下，每触发一次 `runtimeGuidance` 或 `phaseHint` 移位都会把尾部及之后消息前缀打碎，直接拉高 TTFT 与输入账单。

### 根因 3：高耗时/高轮数样本的冗余探测、Java 提示词偏置与工具误选

重点解剖主基线最慢/最贵的 3 个样本 + 探针的 1 个工具报错样本：

1. **`refactor-without-behavior-change`（最慢：18.36s 墙钟 / 15.19s 模型 / 8 轮 / 156,976 输入 / 2,490 输出）**
   - 轨迹回放：
     - `MODEL#3` 在已完整读完 17 行 `orderService.js` 和 33 行测试后，仍花 1 轮跑明知必挂的 `node --test`（+1.84s，+18.3k 输入）；
     - `MODEL#6` 跑完 `node --test` 已 4/4 全绿，但 `MODEL#7` 又额外花 1 轮跑手工 `node -e` 边界脚本（+2.24s，+21.2k 输入）；
     - `MODEL#8` 最终总结写了 **975 输出 Token、耗时 4.74s**（占整题模型总耗时的 **31.2%**！）。
2. **`long-file-targeted-edit`（输入最高：168,091 输入 / 8 轮 / 15.23s）**
   - 探索未并发：先 `list_dir src` + `read_file src/ledger.js`，再单发 `list_dir test`，再单发 `read_file test/ledger.test.js`——仅读 2 个文件就消耗 **3 个模型轮次（~56.5k 输入）**。
   - 首次编辑漏掉浮点舍入：`MODEL#4` 只把 `subtotal + discount` 改成 `subtotal - discount` 没看测试里的舍入断言，跑测试失败后 `MODEL#6` 花 **4.59s / 876 输出 Token** 重新分析并二次编辑 `L75-L76`。
3. **`fix-failing-unit-test`（最高 I/O 比：177.0:1 / 7 轮 / 129,891 输入）**
   - **提示词语言偏置触发无效检索**：`MODEL#1` 第一枪竟然调用了 `glob_files(pattern=**/*.java)`（返回空），随后 `MODEL#2` 又动用 `run_command(find . -type f ...)`——在一个只有 2 个 JS 文件的工作区白烧 **2 轮请求（~35k 输入 Token）**。对照 `pilot-core/src/main/resources/prompts/tools/glob_files.md`、`search_text.md`、`apply_patch.md`、`system/output.md`，示例清一色为 `.java`，且初始上下文没有提供轻量的工作区根文件摘要。
4. **`frontend-form-a11y`（前缀击穿最多：3 次 / 15.25s）**
   - `MODEL#4` 跑完 `node --test` 已经全绿，但 `MODEL#5` 又额外 `read_file src/form.js` + `run_command node -e ...` 做冗余复检（多烧 1 轮 +20.4k 输入 + 1.5s）。
5. **`steer-mid-run`（加压探针唯一工具报错：`editErrorCount=1`）**
   - `MODEL#4` 已 `read_file src/outline.js`，却在 `seq 39` 误用 `create_file` 覆写已有文件，触发 `ERROR: 文件已存在: src/outline.js，请改用 edit_file 修改`，被迫多走 1 轮（+1.48s，+19.6k 输入，+387 输出）才切回 `edit_file` 完成。

### 根因 4：收尾状态准确性分析（为何本批 0% 假阴性，以及真正的风险面在哪里）

- **本批实测数据**：
  - 主基线 6/6、加压探针 3/3、烟测 1/1，合计 **10/10 全部 `terminalStatus=COMPLETED`、`runOutcome=COMPLETED`、`failureCode=null`、`validationStatus=passed`**。
  - `closingFalseNegativeCount = 0`，`closingFalseNegativeRate = 0.0%`，`closingStatusAccuracy = 100.0%`。
- **独立裁判冷酷审计（为什么不能据此宣布“无假阴性问题”）**：
  - 核对 `pilot-core/src/main/java/com/pilot/core/loop/RunFinisher.java:51-95`，Pilot 产生“活已干完但被判未完成”的两条真实生产路径是：
    1. **PlanGate 假阴性（`RunFinisher.java:86-95`）**：模型完成了代码与测试，但忘记调用 `update_plan` 勾选最后一项 `openSteps` -> 被强行落为 `RunOutcome.PARTIAL` + `RunFailureCode.TASK_INCOMPLETE`，正文追加 `本轮为部分交付，尚未完成`，会话状态落为 `INTERRUPTED`；
    2. **LintGate / CompletionGate 假阴性（`RunFinisher.java:51-70`）**：改动功能正确且测试通过，但项目 lint 告警或存量规范问题导致 `nudge.halt()` -> 被强行落为 `RunOutcome.BLOCKED` + `RunFailureCode.TASK_INCOMPLETE`。
  - **本批全部 10 次运行中，`toolCounts.update_plan` 合计为 `0`，且 9 个零依赖夹具均无 ESLint/Checkstyle 配置（`LintGate=UNCONFIGURED`）**。也就是说，当前 `tasks.json` 的小规模夹具**天然绕开了两条收尾门禁**。
  - **历史参照证据**：在 `evaluation/REAL_MODEL_EVAL_2026-11-16.md` 中，`refactor-without-behavior-change #3` 就曾发生“外部验收通过但运行终态为 `FAILED(MODEL_ERROR)`”的真实假阴性；同时在开启 `update_plan` 或 `LintGate` 的真实仓库任务上，上述两条门禁仍是高风险点。

### 根因 5：评测基础设施自身的测量误差披露

- `runner.mjs` 默认 `pollMs = 3000`（无 steer 时每 3 秒轮询一次 `/diagnostics`），导致主基线 6 个任务的 `executionSeconds` 全部量化对齐到 3 秒整数倍（`9.07s / 12.08s / 12.11s / 15.08s / 15.09s / 18.21s`），平均比服务端真实模型+工具耗时（`10.45s`）多出 **+3.16s（+30.2%）** 的轮询等待虚高；P50 从真实 ~9.8s 抬升至 12.3s。
- 服务未配置 `deepseek-flash` 单价，导致 `costUsd`、`costPerSuccessfulTaskUsd` 均为 `null`，当前只能以 **输入/输出 Token + KV Cache 命中率** 作为效率代理指标。

---

## 6. 给 Wave 1 / Wave 2 各事业部的量化改进靶点

| 责任方向 | 优先级 | 靶点问题（数据证据） | 建议改进动作 | 预期量化收益（V1 验收目标） |
| --- | --- | --- | --- | --- |
| **一事业部（执行内核 & 缓存引擎）** | **P0** | 1) `tools` Schema 常驻 **13,828 Token（69%）**，首轮底噪 17.4k；<br>2) `system/base.md:5` 头部插 `{{workspace}}` 导致跨会话首轮缓存 **0%（0/9）**，吞掉 **81.1%** 非缓存输入 | 1) 非核心工具（`office`/`web_*`/`lsp`/`memory`/`process_*` 等）改按需延迟加载（Deferred Tools），首轮工具 Schema 压到 ≤ 4k~5k；<br>2) 把 `{{workspace}}`、`{{today}}` 移出静态 System Prefix 放到首条 User/Context 消息尾，保持跨会话 System+Tools 字节级完全一致 | 首请求输入 Token **17.4k → ≤ 8k（-54%）**；单任务均值输入 Token **126k → ≤ 60k**；跨会话首轮缓存命中 **0% → ≥ 60%** |
| **一事业部（执行内核 & 缓存引擎）** | **P0** | 临时尾部注入（`phaseHint` + `runtimeGuidance`）导致 **100%（9/9）任务出现 `history_changed`**，占非首轮请求的 **33%~40%** | 1) 取消 `RuntimePromptAssembler` 的“闪现-清退”式临时消息，改为可持久化追加或合并到相邻 tool result 尾部；<br>2) `list_dir` 纳入 `PHASE_HINT_EXPLORE_TOOLS` 或直接用首条消息轻量工作区根目录清单替代 `phaseHint` | 非首轮 `history_changed` 前缀破坏率 **33.3% → ≤ 5%**；长链路 KV Cache 命中率稳定 **≥ 90%** |
| **一事业部 / 二事业部（收尾门禁 & 规划）** | **P1** | `RunFinisher.java:86-95` 对“代码与测试全过但模型忘勾 `update_plan`”直接判 `PARTIAL/TASK_INCOMPLETE`；`LintGate` 阻断直接标 `BLOCKED/TASK_INCOMPLETE` | 区分“已验证核心目标达成但计划清单未同步”与“真实未完成”，提供自动收敛/软提示而非误标失败；收尾态分离验证结论与格式告警 | 补齐含计划/Lint 夹具后，收尾假阴性率 **≤ 2%**、状态准确度 **≥ 98%** |
| **二事业部（工具链 & 提示词）** | **P1** | 1) 提示词示例全为 `.java` 引发 `glob_files(**/*.java)` 误检索（浪费 2 轮/35k Token）；<br>2) 已有文件误用 `create_file`（`steer-mid-run` 多烧 1 轮）；<br>3) 测试全绿后仍多做 1 轮冗余 `node -e` 与近千字冗长总结（占模型耗时 31%） | 1) 去除提示词示例单语言偏置，在首条消息注入 ≤20 行工作区顶层目录摘要；<br>2) 强化“已有文件用 `edit_file`/`apply_patch`”与“目标测试已全绿时直接简洁交付”指令 | 平均轮数 **6.5 轮 → ≤ 4.5 轮**；输出总结延迟下降 **≥ 30%**；`I/O Token 比` **87:1 → ≤ 45:1** |
| **独立裁判（Eval Wave 2）** | **P1** | 1) 现有零依赖小夹具未触发 `update_plan` 和 `LintGate`，无法压测收尾假阴性；<br>2) 3s 轮询间隔带来 ~3.2s 墙钟虚高；<br>3) 单轮 `--repeat 1` 仅作摸底，不具统计显著性 | 1) 新增 4~6 个强制多步计划 + 配置 ESLint/多文件回归的高难夹具，专攻收尾假阴性与长链路缓存稳定性；<br>2) 降低无 steer 轮询间隔或直接基于事件时间戳核算服务端墙钟耗时；<br>3) Wave 1 合并后用 `--repeat 3` 对齐同合同跑严格 A/B 门禁 | 补齐假阴性可观测盲区，支持 Wave 1→Wave 2 严格统计对照 |

---

## 7. 这些数字不能说明什么（客观边界声明）

1. **不能替代严格门禁**：本批为 6 任务 × `--repeat 1` 的快速 V0 摸底（外加 3 任务隔离探针），低于 `metrics.mjs` 严格门禁要求的 `≥ 20 任务 × ≥ 3 重复`，只建立 V0 基准与根因靶点，不做显著性宣称。
2. **不能说明不存在收尾假阴性**：如 §5.4 所示，全部 10 次运行均未触发 `update_plan` 与 `LintGate`，真实大型仓库下的收尾假阴性风险尚未被本套夹具覆盖。
3. **不能外推到生产大仓库或复杂审批流**：本批运行在 `permissionMode=AUTO` 与 <250 行零依赖 Node 夹具上，未覆盖人工审批中断、超长上下文压缩（`compactionCount=0`）或上游限流故障。
4. **金额成本未知**：`costUsd` 为 `null`（服务未配置模型单价），成本评估以精确观测的 `inputTokens` / `outputTokens` / `cachedInputTokens` 为准。
