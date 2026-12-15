# 可靠性：持久化、重启与长稳

[English](../reliability.md) | [简体中文](reliability.md)

> 最后更新：2026-12-15

在大型代码仓库中，最糟糕的故障不是慢，而是运行中途崩溃导致状态错乱。本文记录 Pilot 的自动化持久性测试套件、**2026 年 12 月 104 项本地可靠性审计**、协议连续性验证工具、崩溃恢复边界、本机长稳基线以及脱敏诊断导出能力。

---

## 1. 自动化持久性与崩溃恢复测试

| 测试套件 | 覆盖范围 |
| --- | --- |
| `ServerDurabilitySoakTest` | 连续 30 轮会话事件写入期间反复关闭并重开 SQLite，验证事件序号连续、状态保留且继续追加不跳号；4 个并发会话各自序号独立连续；工具执行账本重启后可复用有效记录，若文件被外部修改则拒绝复用。 |
| `InterruptedRunRecoveryTest` | 重启时**先于接收新请求之前**将遗留 `RUNNING` 与 `WAITING_APPROVAL` 会话收尾为 `INTERRUPTED`（消除重启租约竞态），不会静默续跑待审批操作，也不改写终态或空白会话。 |
| `TaskControlRecoveryTest` | 重启仅中断遗留 `ACTIVE` 任务契约，完整保留 `PAUSED`、`AWAITING_REVIEW`、`COMPLETED`、`FAILED` 状态以及任务目标与验收条件。 |
| `RecoveryAndTimeTravelIntegrationTest` | 写前快照（含 Shadow Git 崩溃安全快照）、检查点完整性校验与回滚路径端到端验证。 |
| `SessionCoordinationServiceTest` | 并发目录租约互斥（仅一个持有者成功）、父子目录冲突检测、非 Git 目录无死锁协调以及 TTL 到期自动释放。 |
| `SubagentRecoveryTest` | 重启将遗留 `running` 子代理收尾为 `stopped` / `INTERRUPTED`，不改动已结束子代理。 |
| `GitWorktreesRecoveryTest` | 启动时清理磁盘目录已消失的陈旧 worktree 登记记录，不误删仍在运行的 worktree。 |
| `CommandTaskManagerHardKillTest` *（真实进程级，`pilot-core`）* | 在独立 JVM 中启动后台命令并对持有者进程发送 `SIGKILL`（绕过优雅 `close()`）。重启后遗留 `RUNNING` 收尾为 `INTERRUPTED`、保留原 PID 供人工排查、不再计入目录活跃任务，且恢复与 `stop` 均不向旧 PID 发送信号（避免 PID 复用误杀）；重复重启幂等一致。 |
| `GitWorktreesMergeCrashTest` *（真实进程级，`pilot-server`）* | 在 worktree 三方合并写回主工作区中途发送 `SIGKILL`。验证半写状态不会被误报为交回成功、用户真实 `.git/index` 保持干净，且服务端重启不会自动重放或重复合并。 |

### 运行测试套件

**macOS / Linux：**

```sh
./mvnw -o -pl pilot-server -am \
  -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,TaskControlRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**Windows（PowerShell）：**

```powershell
.\mvnw.cmd -o -pl pilot-server -am `
  "-Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,TaskControlRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test
```

也可通过仓库级可靠性脚本一键运行：`node scripts/verify-reliability.mjs`，或使用统一跨模块验证入口 `node scripts/dev-verify.mjs --quick`。

---

## 2. 2026 年 12 月可靠性审计与连续性验证

### A. 本地 Agent 104 项可靠性审计（12 月 12 日）

记录于 [LOCAL_AGENT_QUALITY_2026-12-12.md](../../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md) 与 [LOCAL_AGENT_CHECKLIST_2026-12-12.md](../../evaluation/LOCAL_AGENT_CHECKLIST_2026-12-12.md)（基线 `5ad7802a`），Pilot 按 **13 组回归类别（A–M）追踪 104 个核查点**，并严格区分证据等级（**19 项直接验证**、**75 项部分覆盖**、**10 项待直接取证**——明确不折算为笼统的完成百分比）。本轮审计在真实用户入口捕获并闭环了三项关键缺陷：

1. **重启租约竞态（`1a97d8a3`）**：启动恢复如今会在服务端对外接受新 API 请求前收尾中断运行，同时完整保留活跃检查点。已通过 [`evaluation/harness/recovery-smoke.mjs`](../../evaluation/harness/recovery-smoke.mjs) 端到端验收（**8/8** 双会话 `SIGKILL` + SSE 游标回放断言）。
2. **已量化日志写入热点**：在 **25 MiB 输出 / 10 MiB 落盘上限**压测中，有界日志写入耗时从 **>45.22s（仍未结束）** 降至两轮完整构建的 **4.44s / 5.65s**（严格限定于该日志写入热点，不夸大为整体任务提速）。
3. **宿主机侧浏览器保存归因**：浏览器观测现通过 `browser_agent` 校验动作、当前标签页、必需确认文案与源站修订版本，杜绝点击保存按钮后遭遇 HTTP 500 却被误报为已保存。

### B. 多步协议连续性与 SSE 心跳（12 月 12 日）

- **连续性验证工具（[`scripts/verify-model-continuity.mjs`](../../scripts/verify-model-continuity.mjs)）**：覆盖 **8 个会话 / 94 次模型请求 / 81 次工具执行**，包含 52 步连续文件操作、运行中服务端重启、流式断连以及 400/422 可选字段拒绝恢复——确认历史推理片段缺失降至 **0**（原 58 处），提供商参数失配降至 **0**（原 73 处）。详见 [MODEL_ADAPTATION_2026-12-12.md](../../evaluation/MODEL_ADAPTATION_2026-12-12.md)。
- **标准 SSE 心跳帧（`c2a7ad44`）**：服务端保活发送标准 `event:heartbeat` 帧，避免长思考阶段触发 45 秒误判断连超时。

---

## 3. 本机只读长稳压测工具（`tools/soak-local.mjs`）

```sh
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
# 8 小时连续稳定性压测：
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 28800 --concurrency 4
```

该工具仅压测只读接口（`health`、`sessions`、`projects`、`settings`），输出总请求数、错误分类以及 `p50` / `p95` / `p99` / `max` 延迟分位。

**实测基线（2026-12-13，10 秒 / 4 并发冒烟）**：
- **29,481 次请求**，**0 错误**
- 延迟分布：**`p50 = 1 ms`**、**`p95 = 3 ms`**、**`p99 = 5 ms`**

---

## 4. 明确记录的崩溃边界

所有主要崩溃点均已有自动化测试覆盖（包含审批等待中被杀、子代理运行中被杀、失效 worktree 清理、工具账本重启复用、命令持有者 `SIGKILL`、合并中途 `SIGKILL` 以及双会话重启租约竞态）。以下两条属于刻意设计的保守运维边界：

1. **持有者被 `SIGKILL` 后的孤儿子进程**：Pilot 严格遵循「**绝不向未归属 PID 发信号**」原则，因为操作系统可能在崩溃后复用该 PID。重启后 Pilot 将任务标为 `INTERRUPTED` 并保留原始 PID，供用户人工核查或终止存活的孤儿进程。
2. **worktree 合并中途遭遇 `SIGKILL` 的半写状态**：若宿主机在合并写回中途崩溃，Pilot 遵循「**不静默自动回滚**」原则。半写文件在工作区中清晰可见且不污染 `.git/index`，重启不会自动重试或重复叠加写入，交由用户显式核对与处理。是否演进为基于崩溃日志的一键回滚，留作后续显式设计决策，而非私下猜测。

---

## 5. 脱敏诊断导出与实时运行环境视图

打开 **设置 → 诊断 → 导出诊断**（或调用 `GET /api/diagnostics/export?sessionId=...`）可生成脱敏 JSON 诊断包（`sanitized=true`），包含：

- `environment`：运行时形态（`classes` / `jar`）、`dataDir`、`tempDir`、当前沙箱模式、可用状态、隔离强度（`full` / `partial`）及平台摘要；
- 最近 200 条脱敏会话事件、最近失败的模型请求（状态码、重试次数、延迟）以及启动恢复报告。

**实测导出快照（2026-12-13，Windows 临时测试实例）**：

```text
runtime=classes
dataDir=E:\PilotData\data-diag-test
tempDir=E:\PilotData\data-diag-test\tmp
sandbox mode=WORKSPACE_WRITE available=true enforcement=partial
sanitized=true
```

所有文本字段在组装前均经 `SecretScrubber` 处理，整包 JSON 还会再执行一轮递归脱敏——绝不携带 API 密钥、Cookie、Bearer 令牌或口令。**设置 → 诊断** 页面直接实时展示同一份运行环境摘要，无需先导出文件即可查阅。

---

## 相关文档

- [基准评测与工程验证](benchmarks.md) — 2026 年 12 月评测数据与 0-Token `recovery-smoke.mjs`（`8/8` 断言）
- [工程成熟度与完善状态](improvement-status.md) — 2026 年 12 月完整加固与构建门禁总账
- [部署与运维指南](deployment-and-operations.md#6-备份离线恢复与回滚) — 校验备份与离线 `maintenance restore` / `rollback`
- [Windows 命令沙箱](windows-sandbox.md) — fail-closed Windows 沙箱行为与 ACL 修复
