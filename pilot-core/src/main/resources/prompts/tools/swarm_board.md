读写会话内的蜂群共享消息板与原子子任务看板（`swarm_board`），供主协调者与多个并行子代理协同工作。

- **适用场景**：`/swarm` 消息板协调、`/teamwork` 多子代理长周期分工、需要多个并行子代理互相同步接口决策、阻塞状态或原子认领子任务时。
- **核心动作**：
  - `status`：查看所有共享子任务状态（open/claimed/done/blocked）与最近 15 条消息。
  - `create_task`：创建共享子任务并声明 `owned_paths`，供子代理认领。
  - `claim_task`：原子认领一个 `open` 子任务（省略 `task_id` 时自动认领首个 `open` 任务；已被他人认领会立即拒绝，防止重复修改）。
  - `release_task`：将自己认领（或协调者指定的）`claimed` / `blocked` 子任务释放回 `open`，供其他成员接手，并可附说明 `content`。
  - `complete_task`：标记子任务为 `done` 或 `blocked` 并附精炼结论摘要，自动广播给 `@coordinator`。
  - `post`：发布简洁的协同消息，支持 `@coordinator`、`@all` 或 `@<agentId/name>` 提醒对等成员。
  - `read`：按 `since_seq` 或 `mention` 增量拉取消息。
- **注意**：只发送精炼结论、接口约定与阻塞说明，严禁把完整构建日志或长文件内容贴进消息板。
