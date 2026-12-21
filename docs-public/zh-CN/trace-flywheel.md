# 多 Agent Trace 离线飞轮与提交存活率分析

> 面向 Pilot Ultra Harness 的跨平台、严格只读离线分析 CLI：`scripts/trace-miner/mine-traces.mjs`  
> 相关文档：[基准评测与工程验证](benchmarks.md) · [安全与隐私](security.md) · [可靠性：持久化、重启与长稳](reliability.md)

`scripts/trace-miner/` 提供零外部重型依赖的 Node.js ESM 工具链（兼容 Node 22 与 Windows / macOS / Linux），用于在不修改任何宿主机状态的前提下，把本机多个 AI 编程 Agent 的会话轨迹归一化为统一指标、沉淀脱敏回归样本，并量化 Pilot 修改文件在后续 Git 提交中的存活率与返工率。

---

## 1. 模块组成与 6 大数据源

| 模块 | 职责 |
| --- | --- |
| [mine-traces.mjs](../../scripts/trace-miner/mine-traces.mjs) | CLI 入口、参数解析、受 Git 追踪目录写入门禁与安全落盘 |
| [adapters.mjs](../../scripts/trace-miner/adapters.mjs) | 跨平台只读发现与 6 大来源归一化、Cursor/Grok UUID 去重与流式 `.zst` 读取 |
| [redact.mjs](../../scripts/trace-miner/redact.mjs) | 对齐 Pilot [SecretScrubber.java](../../pilot-core/src/main/java/com/pilot/core/util/SecretScrubber.java) 的全量密钥、邮箱与用户主目录路径脱敏 |
| [metrics.mjs](../../scripts/trace-miner/metrics.mjs) | 统一口径指标计算与脱敏回归样本 / 多仓评测模板生成 |
| [commit-survival.mjs](../../scripts/trace-miner/commit-survival.mjs) | 关联 `.pilot/traces/*.jsonl` 与后续 `git log` 计算文件存活率与返工率 |

### 支持的 6 大只读数据源

1. **Pilot**：工作区 `.pilot/pilot.db`、`.pilot/traces/*.jsonl` 以及 `PILOT_DATA_DIR` / `~/.pilot/data/`。
2. **Codex**：`~/.codex/sessions/**/*.{jsonl,zst}`。检测到本机存在 `zstd` 时自动流式解压；未安装 `zstd` 时优雅跳过 `.zst` 并在报告 `warnings` 中提示。
3. **Antigravity**：`~/.gemini/antigravity/brain/*/.system_generated/logs/transcript.jsonl`。
4. **Cursor / Grok Build**：`~/.cursor/projects/**/agent-transcripts/<UUID>/*.jsonl` 与 `~/.grok/**/projects/**/agent-transcripts/<UUID>/*.jsonl`，按会话 UUID 自动去重，优先保留工具轨迹更完整的一份。
5. **OpenCode**：跨平台只读读取 `opencode.db`（`~/.local/share/opencode/` 或 Windows `%LOCALAPPDATA%/opencode/`），利用 Node 内置 `node:sqlite` 的 `{ readOnly: true }` 模式。
6. **VS Code Chat**：跨平台读取 `workspaceStorage/*/chatSessions/*.{json,jsonl}`（兼容完整 JSON 快照与增量 JSONL Delta 日志）以及 `globalStorage/emptyWindowChatSessions/`。

---

## 2. 统一指标口径

- **一次编辑命中率与失败分布**：统计每次编辑目标的首次尝试命中率（`firstTryEditHitRatePct`）、总成功率与错误桶（`not_found_drift`、`ambiguous_multi_match`、`read_guard_or_stale`、`no_op_identical` 等），并按工具输出失败排行。
- **并行工具批处理率**：统一统计 `avg_tools_per_turn` 与 `parallel_turn_pct`（单轮工具调用数 ≥ 2 的占比）。
- **统一口径 KV Cache 命中率**：严格区分两类 Token 记账口径，避免跨工具虚高或虚低：
  - **累加口径（Antigravity / OpenCode）**：`cache_read / (input + cache_read + cache_write)`（Antigravity 无 `cache_write` 时即为 `cache_read / (in + cache_read)`）。
  - **包含口径（Codex / Pilot / VS Code）**：`cached / in`（其 `input_tokens` 已包含缓存命中部分）。
- **非正常结束率与工具延迟**：统计异常/中断/取消会话占比与工具延迟 P50 / P95（毫秒）。
- **高频生态分布**：输出脱敏后的高频 MCP Server、Skill 与工作区分布。

---

## 3. 常用命令

### 3.1 生成全机统一口径脱敏报告

```bash
node scripts/trace-miner/mine-traces.mjs \
  --output .pilot-eval/trace-flywheel/summary-report.json
```

支持按需限定来源或扫描上限（适合快速抽检）：

```bash
node scripts/trace-miner/mine-traces.mjs \
  --sources pilot,codex,antigravity \
  --max-files 100 \
  --json
```

### 3.2 导出脱敏回归样本与多仓评测模板（`--export-regression`）

```bash
node scripts/trace-miner/mine-traces.mjs --export-regression
```

默认导出到已被 `.gitignore` 忽略的 `.pilot-eval/trace-flywheel/`，产出三份 JSON：

- `summary-report.json`：全机与分来源统一口径指标；
- `regression-samples.json`：按 `(source, tool, errorCategory)` 分桶去重且通过脱敏自检的典型工具失败样本；
- `eval-templates.json`：按脱敏工作区聚合的多仓评测模板与 Harness 断言清单。

### 3.3 计算 Pilot 修改文件的提交存活率（`--commit-survival`）

借鉴 Cursor `ai-code-tracking.db` 思路，纯跨平台 `git log` 关联 `.pilot/traces/*.jsonl` 修改过的文件与后续 `N` 笔提交（默认 `N = 10`）：

```bash
node scripts/trace-miner/mine-traces.mjs \
  --commit-survival \
  --repo . \
  --window 10
```

也可通过 `--since <commit-sha>` 指定显式基线提交，或 `--pilot-traces <dir>` 指定自定义 Trace 目录。

---

## 4. 安全与脱敏边界

1. **只读采集**：所有 JSONL、`.zst` 与 SQLite 数据库均以只读方式访问，不修改源 Agent 状态文件。
2. **全量正则脱敏 + 落盘自检**：导出与报告写入前统一经过 `redactObject()` 脱敏（覆盖 OpenAI / Anthropic / Google / GitHub / AWS / 国内外云厂商前缀、Bearer / Basic、JWT、Cookie、PEM 私钥、数据库/JDBC URL 口令、Webhook Token、邮箱与 Windows/macOS/Linux 绝对用户主目录路径），并由 `containsSensitiveData()` 执行二次门禁校验；若发现残留敏感片段则直接中止落盘。
3. **禁止污染 Git 仓库**：`--export-regression` 内置目录安全门禁（`assertSafeExportDirectory`），拒绝向任何受 Git 追踪的目录写入产物；仅允许 `.pilot-eval/`、被 `.gitignore` 忽略的目录或仓库外路径。严禁将私有 Trace 数据提交进版本库。

---

## 5. 与 Pilot 评测闭环结合

1. **发现真问题**：定期在本机运行 `mine-traces.mjs --export-regression`，从 `summary-report.json` 与 `regression-samples.json` 定位高频工具失败桶、低并行率场景或 KV Cache 退化点。
2. **沉淀零 Token 单测**：将典型脱敏失败模式转化为 `pilot-core` / `scripts/trace-miner/` 合成夹具单测，防止同一工具人体工学或环境分诊问题回归。
3. **追踪长期代码质量**：在真实迭代周期中运行 `--commit-survival --window 10`，将 Pilot 改动存活率与返工率与 [基准评测与工程验证](benchmarks.md) 中的 Pass@1 / KV Cache 指标联合追踪。
4. **运行自动化自测**：

```bash
node --test scripts/trace-miner/trace-miner.test.mjs
```
