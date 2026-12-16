主会话专属的多会话主从派发、主动看门狗巡检、纠偏、结果收集与取消工具。每个被委派的执行子会话都是侧边栏可见、支持随时人工打开观看与接管的真实 Pilot 会话；派发后交由事件驱动 + 定时看门狗巡检并在完成、停滞、待审批或重试耗尽时自动唤醒主会话，严禁轮询空转。

支持的 `action`：
- `dispatch`：派发任务到已有同作用域会话（指定 `worker_session_id`）或自动新建可见子会话（提供 `title`、`objective`、可选 `acceptance_criteria`、`isolated_worktree`、`auto_retry`、`skill`、`model_profile_id`）；内置防互派环、最大深度 2、单主会话最多 8 条活跃委派护栏；
- `status`（只读）：查看当前主会话全部委派态势与全局看门狗健康指标；
- `collect`（只读）：收集指定 `delegation_id` 或全部子会话的最新产出摘要、变更文件清单、验证状态与看门狗计数；
- `steer`：向指定 `delegation_id` 的执行会话发送实时纠偏指令（`message`，运行中实时注入，空闲时启动新一轮继续执行）；
- `cancel`：取消指定 `delegation_id` 委派（附可选 `reason`），立即中止运行中的执行会话并释放其文件占用；
- `merge`：安全合并已完成且启用独立 worktree 的 `delegation_id` 子会话分支到主工作区当前分支（冲突时自动 `git merge --abort` 恢复干净并返回冲突文件清单）；
- `patrol`（只读）：立即触发一次全局看门狗巡检并返回最新巡检记录。
