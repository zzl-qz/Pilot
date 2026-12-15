# 基准评测与工程验证

[English](../benchmarks.md) | [简体中文](benchmarks.md)

> 最后更新：2026-12-15  
> 可复现评测套件与原始脱敏产物：[evaluation/multi-swe-bench/](../../evaluation/multi-swe-bench/README.zh-CN.md) · [完整报告（2026-11-27）](../../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/REPORT.zh-CN.md)

Pilot 使用**可复现、销毁型容器隔离、官方隐藏单测验收**的基准流水线检验编码能力与运行时可靠性，而不依赖精选演示。

---

## 1. 评测方法论

- **官方题库**：[ByteDance-Seed/Multi-SWE-bench-flash](https://huggingface.co/datasets/ByteDance-Seed/Multi-SWE-bench-flash) 分层抽样 40 题（**Java 20 + TypeScript 20**，覆盖 `fasterxml/jackson-databind`、`fasterxml/jackson-dataformat-xml`、`google/gson`、`googlecontainertools/jib`、`vuejs/core`、`darkreader/darkreader`、`mui/material-ui` 共 7 个真实开源仓库）。
- **评测前 Golden 自检（0-Token）**：全部 **40/40（100%）** 题目在本机 Docker 通过官方 Golden Patch 测试后才锁定题集（见 [flash-java-ts-40-verified.meta.json](../../evaluation/multi-swe-bench/datasets/flash-java-ts-40-verified.meta.json)）。
- **防泄题与反作弊隔离**：每轮运行在独立销毁型 `mswebench/*` Docker 容器中删除全部 `/home/*.patch` 与 `/home/*run.sh`，并将 Git 历史压缩为单一 `baseline` 提交。全部 104 轮真模型运行反作弊审计结果：**0 违规**。
- **严格配对交错 A/B（`--interleave`）**：固定同一模型（`gpt-6.1-sol`）与端点，按题交替对比 `v0-0caa2257`（Wave 1–4 与 Harness v1–v6 前基线）与 `v1-9b862d35`（`A(t1), B(t1), ...`），单题上限 30 分钟、零人工介入。
- **官方 Docker 串行评分**：所有补丁均交由上游 `multi_swe_bench` 串行验收（`--workers 1`，**0 评分器异常**）。

---

## 2. 主实验核心结果（固定模型 `gpt-6.1-sol`，40 道已验证题目）

| 核心指标 | `v0-0caa2257`（优化前） | `v1-9b862d35`（优化后） | 变化 |
| --- | ---: | ---: | ---: |
| **官方标准 `pass@1`（95% Wilson CI）** | **50.0%** (20/40, `[35.2%, 64.8%]`) | **60.0%** (24/40, `[44.6%, 73.7%]`) | **+10.0 pp** |
| **严格端到端 `COMPLETED & Pass`（95% CI）** | **45.0%** (18/40, `[30.7%, 60.2%]`) | **57.5%** (23/40, `[42.2%, 71.5%]`) | **+12.5 pp** |
| — **Java 子集（20 题）** | 50.0% (10/20) | **75.0%** (15/20) | **+25.0 pp（5 胜 0 负）** |
| — **TypeScript 子集（20 题）** *（官方 / 严格）* | 50.0% / 40.0% | 45.0% / 40.0% | -5.0 pp / 0.0 pp |
| **首次编辑前定位轮次** | 9.87 | **5.85** | **-40.7%** |
| **平均模型请求轮次 / 题** | 29.0 | **23.1** | **-20.3%** |
| **总输出 Token** | 222,260 | **182,995** | **-17.7%** |
| **Prompt Cache 命中率** | 59.2% | **61.8%** | **+2.5 pp** |
| **Harness 编辑空转 / 空补丁故障** | 2 / 1 | **0 / 0** | **归零** |

### 配对显著性检验（双侧精确 McNemar 检验）

- **全集 40 题**：官方口径 2×2 = `18 双过 / 2 仅 v0 / 6 仅 v1 / 14 双未过`（`p = 0.289`）；严格口径 2×2 = `16 / 2 / 7 / 15`（`p = 0.180`）。
- **Java 20 题**：`10 双过 / 0 仅 v0 / 5 仅 v1 / 5 双未过`（**零回退**，`p = 0.0625`）。

---

## 3. 重复稳定性验证（`k=3`，12 题分层子集 = 36 轮独立运行）

基于 `v1-9b862d35` 在 6 Java + 6 TypeScript 题目上执行 3 轮独立容器运行（[flash-stability-12.ids.json](../../evaluation/multi-swe-bench/datasets/flash-stability-12.ids.json)）：

- **官方标准口径**：**`avg@3 = 55.6%`**（20/36）· **`pass^3`（3/3 全过一致性）= `50.0%`**（6/12）· **`pass@3`（≥1/3）= `58.3%`**（7/12）。
- **确定性表现**：**11/12（91.7%）** 题目三轮结果完全一致（其中 **6/6 Java 题零方差**，`avg@3 = pass^3 = 66.7%`），仅 `vuejs__core-11491` 出现一次超时波动（`TIMEOUT / PASS / PASS`）。

---

## 4. 确定性崩溃与 SSE 恢复验收（0-Token）

在 `pilot-9b862d35.jar` 上运行 `evaluation/harness/recovery-smoke.mjs`，**8/8 断言全部通过**（[recovery-smoke.json](../../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/recovery-smoke.json)）：
- 两个并发活跃会话在进程强杀后各自独立接管恢复；
- 已持久化的工具结果在恢复时直接注入，**副作用零重放**；
- SSE 断线重连按严格单调游标回放，**无漏事件、无重复事件**。

---

## 5. 透明边界与 Trace 驱动的后续修复

- **模型与端点范围**：本轮评测使用 `https://tokenmarket.cheap` 上的 `gpt-6.1-sol`。同模型配对交错对照用于隔离 Pilot Harness 的工程增量，绝对分数不宜直接与其他模型或端点横向对比。
- **统计功效说明**：在 `n = 40` 样本量下，全集 McNemar `p` 高于 `0.05`，因此结果连同 95% Wilson 置信区间、`k=3` 方差与效率指标一并透明披露。
- **Trace 审计定位的后续改进**：（1）`CompletionGate` 补充 Mocha 与自定义 npm script 测试识别（`mui__material-ui-23778` 出现 3/3 有效补丁被误标 `BLOCKED`）；（2）`edit_file` 写后自动 lint 在 monorepo 中优先使用仓库本地 `node_modules/.bin` / `pnpm exec` 而非全局 `eslint`。

查看每道题的逐题矩阵或本机复现评测，见 [evaluation/multi-swe-bench/README.zh-CN.md](../../evaluation/multi-swe-bench/README.zh-CN.md) 与 [per-task-matrix.json](../../evaluation/multi-swe-bench/results/2026-11-27-0caa2257-vs-9b862d35/per-task-matrix.json)。

---

## 相关文档

- [与验证类工具的差异](verification-approach.md) — 运行时内生验证架构
- [可靠性：持久化、重启与长稳](reliability.md) — 进程级 `SIGKILL` 测试与长稳指标
- [代码索引评测](index-evaluation.md) — 符号索引构建与查询延迟基准
- [工程完善状态](improvement-status.md) — 最新工程验证汇总
