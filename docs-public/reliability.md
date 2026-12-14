# 可靠性：持久化、重启与 soak

大型项目最怕的不是慢，是跑一半状态乱了。这里记录现有的自动化证据和手动检查清单。

## 自动化测试

| 测试 | 覆盖点 |
| --- | --- |
| ServerDurabilitySoakTest | 30 轮会话事件写入后关闭/重开 SQLite，事件序号连续、状态保留、继续追加不跳号；4 个会话并发写入各自序号连续；工具调用账本重启后可复用，文件被改过则拒绝复用 |
| InterruptedRunRecoveryTest | 重启时把遗留 RUNNING 会话收尾为 INTERRUPTED，终态/空白会话不动 |
| TaskControlRecoveryTest | 重启只中断 ACTIVE 任务，PAUSED/AWAITING_REVIEW/COMPLETED/FAILED 与目标/验收保持不变 |
| RecoveryAndTimeTravelIntegrationTest | 快照、检查点与回退路径 |
| SessionCoordinationServiceTest | 同位置并发占用只有一个成功，父子目录冲突、TTL 到期释放 |
| SubagentRecoveryTest | 重启把遗留 running 子代理收尾为 stopped / INTERRUPTED，已结束的不被改写 |
| GitWorktreesRecoveryTest | 启动清理目录已消失的 worktree 登记，不误删仍在的目录 |
| InterruptedRunRecoveryTest | 含等审批场景：重启把 WAITING_APPROVAL 收尾为 INTERRUPTED，不会静默续跑 |

跑法：

``bash
mvn -o -pl pilot-server -am -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,TaskControlRecoveryTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
``

## Soak 脚本

``bash
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
# 长稳：--seconds 28800（8 小时）
``

只打只读接口（health / sessions / projects / settings），输出请求数、错误明细和 p50/p95/p99/max。
2026-12-13 的一次 10 秒 / 4 并发冒烟：29,481 请求、0 错误、p50 1ms、p95 3ms、p99 5ms。

## 仍需补齐的崩溃点

- 工具执行中 kill：写文件账本已覆盖复用/拒绝复用，命令子进程被 kill 时的收尾还没有真实进程级用例。
- worktree 合并中 kill：启动只清理"目录已消失"的登记，合并过程中的半合并/分支残留还没有真实 kill 用例。

已覆盖：等审批时 kill（会话收尾为 INTERRUPTED）、子代理运行中 kill（重启收尾）、
worktree 登记失效清理、工具账本重启复用。
## 诊断导出包

设置 → 诊断 → 导出诊断（或 GET /api/diagnostics/export?sessionId=...）会生成脱敏 JSON，包含：

- environment：运行时形态（classes / jar）、数据目录、临时目录、沙箱模式、
  沙箱是否可用、隔离强度（ull / partial）与平台摘要。
- 最近 200 条事件、最近失败的模型请求（错误码/重试次数/延迟）、启动恢复报告。

实测（2026-12-13，临时实例）：

``text
runtime=classes
dataDir=E:\PilotData\data-diag-test
tempDir=E:\PilotData\data-diag-test\tmp
sandbox mode=WORKSPACE_WRITE available=true enforcement=partial
sanitized=true
``

打包前所有文本都会走 Redaction，整包再做一次递归脱敏；不会带 API Key、Cookie、令牌或密码。

诊断页（设置 → 诊断）现在直接显示同一份运行环境：运行时形态、数据/临时目录、沙箱模式与平台状态，
不用先导出 JSON 才能看。
