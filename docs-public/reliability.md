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

下面这些还没有"真 kill 进程"的自动化用例，只靠单元/集成测试覆盖了状态机：

- 工具执行中 kill（命令子进程、写文件）
- 等审批时 kill（审批恢复后不应重复执行）
- 子代理运行中 kill（子会话、worktree 不泄漏）
- worktree 合并中 kill（不能出现半合并）

后续会按这四点补矩阵测试，每个点都验证：会话从断点继续、工具副作用不重复、租约/占用释放、
worktree 无孤儿。