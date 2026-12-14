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
| CommandTaskManagerHardKillTest | 真实进程级（pilot-core）：后台命令在独立 JVM 里跑起来后，对持有者进程 SIGKILL，不走 `close()` 优雅关闭。重启把遗留 RUNNING 收尾为 INTERRUPTED、保留原 PID 供排查、不再计入"本目录正在运行"；孤儿子进程仍存活，恢复与 `stop` 都不按旧 PID 发信号（PID 可能已被系统复用）；重复重启结论一致 |
| GitWorktreesMergeCrashTest | 真实进程级（pilot-server）：worktree 交回（三方合并写回原目录）在写入中途被 SIGKILL，原目录停在半写状态且不会被当成成功交回，工作区改动未应用、用户真实 `.git/index` 不被污染；重启不会自动重放已完成的交回，不会出现重复内容 |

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

- 工具执行中 kill：已补真实进程级用例（CommandTaskManagerHardKillTest）。当前口径是「不碰旧 PID」——
  被强杀后孤儿子进程会继续跑，Pilot 重启只把任务收尾为 INTERRUPTED，不代用户回收进程树；
  需要彻底终止时应由用户按记录的 PID 自行处理。
- worktree 合并中 kill：已补真实进程级用例（GitWorktreesMergeCrashTest）。当前口径是「不自动回滚」——
  写入中途被强杀会在原目录留下半写内容，交回不会自动重试或回滚；残留需要用户确认后自行处理。
  这条边界如果要收紧（例如交回前写入崩溃日志并支持一键回滚），需要先改实现再补用例。

已覆盖：等审批时 kill（会话收尾为 INTERRUPTED）、子代理运行中 kill（重启收尾）、
worktree 登记失效清理、工具账本重启复用、命令子进程持有者被强杀、worktree 合并中途被强杀。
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
