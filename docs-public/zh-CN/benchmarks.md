# 基准评测与工程验证

[English](../benchmarks.md) | [简体中文](benchmarks.md)

> 最后更新：2026-12-17  
> 可复现套件与已追踪报告：[Codex 对标五题同台评测（2026-12-17）](../../evaluation/CODEX_PARITY_BENCHMARK_2026-12-17.md) · [Multi-SWE-bench 评测套件](../../evaluation/multi-swe-bench/README.zh-CN.md) · [Flash V2 最终报告（2026-12-08）](../../evaluation/V2_FINAL_FLASH_2026-12-08.md) · [Wave 4 视觉 QA（2026-12-08）](../../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md) · [本地上下文试验（2026-12-12）](../../evaluation/LOCAL_CONTEXT_2026-12-12.md) · [多模型适配审计（2026-12-12）](../../evaluation/MODEL_ADAPTATION_2026-12-12.md)

Pilot 使用**可复现、外部独立验收的基准评测套件**来衡量编码能力、Prompt Cache 效率、前端视觉品质、协议连续性与运行时可靠性，而非依赖精选演示。以下每一项指标均对应明确的提交号、固定模型与配置，以及透明披露的边界条件。

---

## 1. 2026 年 12 月评测总览

| 评测套件 | 日期 | 范围与方法 | 核心已验证结果 | 已追踪报告 |
| --- | --- | --- | --- | --- |
| **Codex 对标五题端到端生产实测** | 2026-12-17 | 固定 `gpt-6-sol`（`6434ec5a → 54184f2d → 65c470b8 / 59ccac02`）对比 `codex-cli 0.147.0`，覆盖多模块 Maven 起服、全栈 UI 真点击、8 文件重构、模糊需求澄清与 Shell/Cookie 排障 | **5/5 全过（33/33 原子检查项）**；`rover-fullstack` 从 **483s 超时 / 38.9% 缓存 → 288.3s 全绿 / 78.5% 缓存**；`rover-boot` **9 → 0 审批**、请求 **-62%**、输入 Token **-75%**；在 B3（`7/7` vs. `6/7`）与 B5（`6/6` vs. `4/6`）反超 `codex-cli`；全仓 **4,153 条 Java 单测** 通过 | [CODEX_PARITY_BENCHMARK](../../evaluation/CODEX_PARITY_BENCHMARK_2026-12-17.md) |
| **Flash V0 → V1 → V2 内核与 KV-Cache 对比** | 2026-12-07 – 12-08 | 固定 `deepseek-flash` / `AUTO`（`modelConfigHash fd14de63...`）；还原原单测后外部确定性验收 | **100%（6/6）Pass@1** 保持不变；首轮静态开销 **-51.8%**（`17,446 → 8,412`）；热任务跨会话首轮 KV 命中 **0.0% → 94.14%**；未命中输入 **-78.1%**；非首轮前缀断裂 **33.3% → 0.0%** | [V0](../../evaluation/V0_BASELINE_FLASH_2026-12-07.md) · [V1](../../evaluation/V1_COMPARE_FLASH_2026-12-08.md) · [V2](../../evaluation/V2_FINAL_FLASH_2026-12-08.md) |
| **Wave 4 视觉 QA 与设计系统终审** | 2026-12-08 | 36 场景（34 个无头 Chromium + 2 个真实 Electron 桌面端，3 套视口，浅色/深色双主题） | **结论：APPROVE**；DOM 重叠 **6 → 0**；WCAG 2.1 AA 对比度失败 **19 → 0**；60fps 流式压测（`P99 16.8 ms`，0 掉帧）；主 CSS gzip **-9.7%**；视觉评分 **8.0 → 9.3 / 10** | [WAVE4_VISUAL_QA_REPORT](../../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md) |
| **本地上下文治理、DeepSeek KV 与集成门禁** | 2026-12-12 | 1,270 次真实遥测请求 + 10 轮 `dsh` 对照 + 24 轮配对 A/B + 全仓验证门禁 | 纯追加轮次 KV 命中 **98.06%**；自动本地抽取式压缩使未命中输入 **-13.7%**（预算内全过 **10/12 → 11/12**）；全仓门禁 **3,665 Maven + 917 Web + 343 Node** 测试全过 | [LOCAL_CONTEXT](../../evaluation/LOCAL_CONTEXT_2026-12-12.md) · [TRIALS.json](../../evaluation/LOCAL_CONTEXT_TRIALS_2026-12-12.json) |
| **多提供商模型适配与协议连续性** | 2026-12-12 | 12 家提供商 `ModelAdapter` + 8 会话 / 94 请求 / 81 工具回环重放（`verify-model-continuity.mjs`） | 历史推理片段缺失 **58 → 0**；提供商参数失配 **73 → 0**；`ModelAdapterTest` **56/56 PASS** | [MODEL_ADAPTATION](../../evaluation/MODEL_ADAPTATION_2026-12-12.md) |
| **本地 Agent 104 项可靠性审计** | 2026-12-12 | 13 组回归项（A–M）、104 个核查点、真实用户入口故障复现 | **19 项直接验证 / 75 项部分覆盖 / 10 项待直接取证**；修复浏览器保存归因与重启租约竞态；25 MiB 日志写入热点从 **>45.22s 降至 4.44s–5.65s** | [LOCAL_AGENT_QUALITY](../../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md) · [CHECKLIST](../../evaluation/LOCAL_AGENT_CHECKLIST_2026-12-12.md) |
| **Multi-SWE-bench-flash 历史对照基线** | 2026-11-27 | 40 道已验证题（20 Java + 20 TS），Docker 销毁型容器交错 A/B（`gpt-6.1-sol`）+ `k=3` | 官方 `pass@1` **50.0% → 60.0%（+10.0 pp）**；Java **50.0% → 75.0%（5 胜 0 负）**；首次编辑前请求 **-40.7%**；`k=3` **11/12** 零方差；**0/104** 反作弊违规 | [完整报告（2026-11-27）](../../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/REPORT.zh-CN.md) |

---

## 2. 内核演进与 KV-Cache 基准（Flash V0 → V1 → V2，12 月 7–8 日）

为量化 Pilot 12 月内核架构升级——延迟工具裁剪、静态提示词前缀稳定化、`PreFlightLocator`、`InlineCodeDiagnostics` 与 `LintGate` 收尾纪律——的实际收益，我们在固定 `deepseek-flash` / `AUTO` 配置（`modelConfigHash: fd14de63...`）下对 `V0 (6d84b1e8)`、`V1 (de9eb2ff)`、`V2 (4fd8c427)` 三个阶段执行受控对照评测。每道题均在还原原始 `test/` 目录后交由外部确定性测试评分。

### 主基线（6 题 × 1 轮）

| 核心指标 | V0 (`6d84b1e8`) | V1 (`de9eb2ff`) | V2 (`4fd8c427`) | V2 相对 V0 变化 |
| --- | ---: | ---: | ---: | ---: |
| **外部 Pass@1 / 端到端成功 / 收尾准确度** | 100% (6/6) | 100% (6/6) | **100% (6/6)** | 持平（0% 假阴性） |
| **首轮静态输入开销（`MODEL#1` 均值）** | 17,446 | 10,057 | **8,412** *（8,319–8,451）* | **-51.8%**（`tools` -62.7%，`system` -40.9%） |
| **跨会话首轮 KV 缓存命中（全部 / 热任务 2–6）** | 0.0% / 0.0% | 78.49% / 94.01% | **78.87% / 94.14%** | **+78.87 / +94.14 pp** |
| **整体 KV 缓存命中率（`cached / input`）** | 82.95% | 92.91% | **92.05%** | **+9.10 pp** |
| **非首轮前缀断裂（`history_changed`）** | 33.3% (11/33, 6/6) | 0.0% (0/36) | **0.0% (0/29)** | **-100%** |
| **总输入 Token（合计 / 题均）** | 757,618 / 126,270 | 535,499 / 89,250 | **355,698 / 59,283** | **-53.1%** |
| **真实未命中输入（`input - cached`）** | 129,138 | 37,963 | **28,274** | **-78.1%** |
| **总输出 Token（合计 / 题均）** | 8,707 / 1,451 | 11,561 *（V1 回退）* | **8,279 / 1,380** | **-4.9%** *（较 V1 -28.4%）* |
| **输入 / 输出 Token 比** | 87.0 : 1 | 46.3 : 1 | **43.0 : 1** | **-50.6%** |
| **平均模型轮次 / 工具步数** | 6.50 / 8.33 | 7.00 / 8.50 | **5.83 / 7.17** | **-10.3% / -14.0%** |
| **端到端耗时 P50 / P95 / 均值（服务端模型均值）** | 12.3s / 18.4s / 13.8s (9.97s) | 9.3s / 21.3s / 14.25s (10.73s) | **9.3s / 15.2s / 10.72s (8.23s)** | P95 **-17.1%** *（较 V1 -28.4%）* |

### 专项压测、收尾纪律与定位表现

- **独立压力探针（3 题）**：Pass@1 **3/3**，首轮 KV 命中 **0.0% → 94.72%**，真实未命中输入 **60,847 → 9,167（-84.9%）**，端到端 P50/P95 耗时 **12.3s/13.0s → 9.2s/11.1s**。
- **收尾假阴性压力套件**（`closing-plan-and-lint`、`closing-missing-linter-plan`，配套 **116/116** 项 Harness 单元测试）：**100% Pass@1**（V1 4/4，V2 2/2），**0.0%** 收尾假阴性；验证缺失 linter 软放行（`COMPLETED` + 脱敏 `> [!NOTE]`），消除 `.pilot/settings.json` 自相矛盾陷阱，并将通过测试后的冗余复检从 **6/9（V1）降至 0/11（V2）**。
- **前置定位与写后内联诊断**：`PreFlightLocator` 耗时 **0–7 ms**（均值 **2.8 ms**），读取命中率 **19/19（100%）**；`InlineCodeDiagnostics` 在 20 次文件写入中达成 **0 错误 / 0 超时**（常规编辑耗时 `6–32 ms`）。

---

## 3. Wave 4 视觉 QA 与前端设计系统终审（12 月 8 日）

Wave 4 设计系统重构使用 [`pilot-web/frontend/scripts/visual-director-audit.mjs`](../../pilot-web/frontend/scripts/visual-director-audit.mjs) 在 **36 个场景**（34 个无头 Chromium + 2 个真实 Electron 桌面端，覆盖 `1440×900`、`1024×768`、`390×844` 与浅色/深色主题）中执行端到端视觉验收，从首轮 `REJECT`（`77d8f272`）推进至二轮 **`VERDICT: APPROVE`**（`07368aaf`）。详见 [WAVE4_VISUAL_QA_REPORT_2026-12-08.md](../../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md)。

| 质量维度 | 首轮（`77d8f272`） | 二轮终审（`07368aaf`） |
| --- | ---: | ---: |
| **综合结论与视觉评分** | REJECT（`8.0 / 10`） | **APPROVE（`9.3 / 10`，最低分 `9.0`）** |
| **DOM 重叠 / WCAG 2.1 AA 对比度失败** | `6` / `19` | **`0` / `0`** |
| **文档溢出 / 容器溢出 / Console 与页面异常** | — | **`0` / `0` / `0` / `0`** |
| **60fps 流式渲染压测（P50 / P95 / P99 / Max / >33.3ms 帧）** | — | **`16.7 ms` / `16.7 ms` / `16.8 ms` / `16.8 ms` / `0`** |
| **主 CSS Gzip 体积（对比 Wave 3 `51.72 kB`）** | — | **`46.72 kB`（-9.7%）**，`0.00 kB` vendor 膨胀 |
| **护栏单测与 Design Token 洁净度** | 11 项未闭环（2 P0、5 P1、4 P2） | **44/44 PASS**、**11/11 闭环**、纯中性深色面（`\|B - R\| <= 4`）、0 处 `backdrop-filter: blur` |

---

## 4. 本地上下文治理、KV-Cache 与模型连续性试验（12 月 12 日）

### A. DeepSeek KV-Cache 遥测与自动本地抽取式压缩

完整数据记录于 [LOCAL_CONTEXT_2026-12-12.md](../../evaluation/LOCAL_CONTEXT_2026-12-12.md) 与 [LOCAL_CONTEXT_TRIALS_2026-12-12.json](../../evaluation/LOCAL_CONTEXT_TRIALS_2026-12-12.json)（覆盖 `cc6113f6 → 7b5ab2df → eac417c7`）：

- **真实本地 `model.request` 遥测（12 月 7–12 日，22 会话 / 46 轮运行 / 1,270 次观测请求，79.3M 输入 Token）**：整体加权 KV 命中率达 **89.44%**。纯追加主轮次（956 次请求）均值高达 **98.06%**（其中 464 次达 **99%**），而历史改写轮次骤降至 **37.64%**，独立摘要模型压缩请求更跌至 **3.81%**。该观测直接驱动了针对 DeepSeek Flash/V4 的**自动本地抽取式压缩**（零额外摘要模型调用；其他模型亦可手动开启）。
- **只读 5 轮 `dsh` vs. Pilot 对照（`long-chain` 16 模块测试集，顺序互换）**：双方均达成 **10/10** 精确 JSON 数组匹配；合并 KV 命中率 **Pilot 96.00% vs. `dsh` 95.24%**（Pilot 少耗 `1,084` 未命中 Token、多耗 `34,628` 总输入——透明说明 Pilot 在首轮领先，而 `dsh` 在后续轮次首次请求上更紧凑）。
- **统一运行器配对 A/B（6 编码题 × 2 互换轮 = 每侧 12 轮，`deepseek-flash` high）**：
  - 预算内全流程通过率从 **10/12（A）提升至 11/12（B）**（双方独立单测均为 **12/12**，**0** 误报完成或超时）。
  - 请求数 **140 → 133**，总输入 **1,756,840 → 1,532,398（-12.8%）**，未命中输入 **107,176 → 92,526（-13.7%**，其中长上下文压缩题单题节省 **13,560** 未命中 Token，占净节省额 93%），KV 命中 **93.90% → 93.96%**，工具错误 **19 → 16**，总耗时 **235.7s → 242.2s（+2.8%）**。
- **合并后独立复测（`7b5ab2df`，6 题）**：**6/6 通过**，**93.57%** KV 命中率（66/66 观测），**0** 误报完成或重试。
- **全仓集成构建门禁（`eac417c7`）**：Maven `verify` **3,665 通过 / 17 跳过 / 0 失败**（共 3,682 项），Web **917 项单测 + 类型检查 PASS**，Node 独立测试 **343 通过 / 1 跳过**，7 份自动生成 Schema/SDK 产物零漂移，94 请求 / 81 工具连续性验证 + 23 步 Chromium 浏览器审计全部 PASS。

### B. 多提供商协议连续性（`MODEL_ADAPTATION_2026-12-12.md`）

在统一的 12 家提供商 `ModelAdapter`（`ac73f246`）上运行 [`scripts/verify-model-continuity.mjs`](../../scripts/verify-model-continuity.mjs)，覆盖 **8 个会话 / 94 次模型请求 / 81 次工具执行**（包含 52 步连续文件操作、服务端重启、流式断连与 400/422 可选字段拒绝自愈）：

- 历史必需推理片段缺失故障：**58 → 0**
- 提供商参数失配错误：**73 → 0**
- `ModelAdapterTest` 单元测试集：**56/56 PASS**

---

## 5. Multi-SWE-bench-flash 历史对照基线（11 月 27 日）

Pilot 保留可复现、容器隔离的 **Multi-SWE-bench-flash** 交错配对 A/B 评测作为长期历史对照基线（[完整报告](../../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/REPORT.zh-CN.md)、[per-task-matrix.json](../../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/per-task-matrix.json)）：

- **题集与防作弊隔离**：从 [ByteDance-Seed/Multi-SWE-bench-flash](https://huggingface.co/datasets/ByteDance-Seed/Multi-SWE-bench-flash) 分层抽样 40 题（**20 Java + 20 TypeScript**，覆盖 `jackson-databind`、`jackson-dataformat-xml`、`gson`、`jib`、`vuejs/core`、`darkreader`、`mui/material-ui` 7 个真实仓库）。**40/40（100%）** 通过 0-Token Golden Patch 预检验（[元数据](../../evaluation/multi-swe-bench/datasets/flash-java-ts-40-verified.meta.json)）。每轮运行于销毁型 `mswebench/*` Docker 容器，删除预置 patch 与运行脚本并压缩 Git 历史（**0/104** 违规，**0** 评分器异常）。
- **配对交错 A/B（`--interleave`，固定 `gpt-6.1-sol`）**：按题交替对比 `v0-0caa2257` 与 `v1-9b862d35`，单题上限 30 分钟、零人工介入。

| 核心指标（40 道已验证题，固定 `gpt-6.1-sol`） | `v0-0caa2257`（优化前） | `v1-9b862d35`（优化后） | 变化 |
| --- | ---: | ---: | ---: |
| **官方 `pass@1`（95% Wilson CI）** | **50.0%** (20/40, `[35.2%, 64.8%]`) | **60.0%** (24/40, `[44.6%, 73.7%]`) | **+10.0 pp** |
| **严格 `COMPLETED & Pass`（95% CI）** | **45.0%** (18/40, `[30.7%, 60.2%]`) | **57.5%** (23/40, `[42.2%, 71.5%]`) | **+12.5 pp** |
| — **Java 子集（20 题）** | 50.0% (10/20) | **75.0%** (15/20) | **+25.0 pp（5 胜 0 负）** |
| — **TypeScript 子集（20 题）** *（官方 / 严格）* | 50.0% / 40.0% | 45.0% / 40.0% | -5.0 pp / 0.0 pp |
| **首次编辑前平均请求数** | 9.87 | **5.85** | **-40.7%** |
| **每题平均模型请求数** | 29.0 | **23.1** | **-20.3%** |
| **总输出 Token** | 222,260 | **182,995** | **-17.7%** |
| **Prompt Cache 命中率** | 59.2% | **61.8%** | **+2.5 pp** |
| **Harness 编辑空转 / 空补丁故障** | 2 / 1 | **0 / 0** | **归零** |

- **双侧精确 McNemar 检验**：全集 40 题官方 2×2 = `18 双过 / 2 仅 v0 / 6 仅 v1 / 14 双未过`（`p = 0.289`）；严格 2×2 = `16 / 2 / 7 / 15`（`p = 0.180`）。Java 20 题 = `10 / 0 / 5 / 5`（**零回退**，`p = 0.0625`）。
- **重复稳定性（`k=3`，12 道分层子集 = 36 轮运行，[题号清单](../../evaluation/multi-swe-bench/datasets/flash-stability-12.ids.json)）**：官方 **`avg@3 = 55.6%`**（20/36）、**`pass^3 = 50.0%`**（6/12）、**`pass@3 = 58.3%`**（7/12）。**11/12（91.7%）** 题目三轮结果完全一致（其中 **6/6 Java 题零方差**，`avg@3 = pass^3 = 66.7%`）。
- **确定性崩溃与 SSE 恢复（0-Token）**：[`evaluation/harness/recovery-smoke.mjs`](../../evaluation/harness/recovery-smoke.mjs) 通过 **8/8 断言**（[recovery-smoke.json](../../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/recovery-smoke.json)）——双并发活跃会话在强杀后独立接管，已持久化工具结果零副作用重放注入，SSE 游标回放无漏无重。

---

## 6. 透明边界与已闭环的后续修复

- **模型与样本边界**：
  - Multi-SWE-bench-flash（`n = 40`，`gpt-6.1-sol`）全集 McNemar `p > 0.05`，因此连同 95% Wilson 置信区间与 `k=3` 方差一并透明披露，不做泛化统计显著性宣称。
  - Flash V0→V1→V2（`--repeat 1`，`deepseek-flash`）属于快速架构对照 A/B，未达到 `≥20 题 × ≥3 轮` 的严格统计门禁；`costUsd` 为 `null`（未内置静态单价表）；`RepoMap`（`code_symbol mode=map`）在 2–4 文件微缩测试集上未被触发（`0/11`）。
  - Wave 4 视觉 QA 的物理 Chromium/Electron 渲染实测在 macOS arm64 完成；Windows/Linux 安全区样式（`data-desktop-chrome="win32"`）与脚本可移植性已做静态校验，物理 Win/Linux 像素实拍尚在补齐。
  - `ModelAdapter` 新适配的 7 家 Chat 提供商（Qwen、Kimi、OpenRouter、Groq、Mistral、MiniMax、xAI Grok）已通过适配器/协议线格式/回环重放测试（`56/56`），未在仓库 CI 中执行商业付费账号实测。
- **已闭环的 Trace 驱动修复（12 月 8–13 日）**：
  - 11 月 27 日暴露出的写后 lint 与收尾门禁问题（全局 `eslint` 与 monorepo 本地 `node_modules/.bin` 冲突、缺失 linter 假阴性、绿灯后冗余复检）已于 12 月 8–12 日在 `LintGate` 与验证器更新中闭环（`de9eb2ff`、`cc30ba56`、`4c8c409c`、`271d8ea1`）。
  - V2 中出现的 2 次 `create_file` 覆写已有文件现象，已于 12 月 13 日通过新增专用全量覆写工具 `write_file`（`399c47c4`）与唯一 `old_string` 轻量编辑（`f8b4e370`）解决。

---

## 相关文档

- [与验证类工具的差异](verification-approach.md) — 运行时内生验证架构与宿主机侧浏览器归因
- [可靠性：持久化、重启与长稳](reliability.md) — 104 项可靠性审计、`SIGKILL` 测试与长稳指标
- [代码索引与定位评测](index-evaluation.md) — `CodeIndex` / `CodeGraph`、`PreFlightLocator` 与 LSP 3.17 实测
- [工程成熟度与完善状态](improvement-status.md) — 2026 年 12 月工程能力与验证证据总账
