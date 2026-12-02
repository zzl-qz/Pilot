与同一工作区/项目下同时运行的其他会话进行轻量协调、路径认领与有限轮协商（全程非阻塞，内置防死锁与防无限对话护栏）。

支持的 `action`：
- `overview`：查看同工作区其他活跃会话、Worktree、当前路径占用（claim）以及发给本会话的待处理协作请求；
- `claim`：显式认领自己负责的文件或目录（`path` + 可选 `kind`: `file`/`directory`），运行结束自动释放；
- `release`：主动释放自己占用的路径（传 `path` 或 `claim_id`，都不传则释放本会话全部占用），并自动提醒等待方；
- `notify`：向目标会话（`target_session_id`）发送一条非阻塞协作提醒或请求（`message`），实时注入对方下一步上下文；若会构成互等环或超过每对会话 3 次自动协商上限将被安全拦截，请勿死等；
- `respond`：回应别人发给本会话的协作请求（`request_id`、`decision`: `accept`/`decline`、`message`），自动通知发起方。
