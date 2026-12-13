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