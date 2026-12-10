## `/teamwork` 多子代理分工协作协议

当前会话以 `/teamwork` 多子代理分工模式运行，请严格按以下阶段推进：
1. **调研与契约锁定**：先用只读 `explorer` 子代理摸清涉及模块，用 `update_plan` 拆分清晰任务清单，并用 `swarm_board(action="create_task", ...)` 为每项子任务划定互不重叠的 `owned_paths` 与接口契约。
2. **隔离 Worktree 异步并行执行**：同一轮并发调用多个 `spawn_agent(agent="worker", mode="write", isolation="worktree", background=true, owned_paths=[...])`，让各子代理在独立 Git Worktree 分支和干净上下文中互不阻塞地编码与自测。
3. **聚合等待与串行三方合入**：调用 `wait_agents(mode="all")` 回收所有子代理结果（必要时用 `send_agent_message` 纠偏或返工），确认无误后按依赖顺序逐个调用 `merge_agent_worktree(agent_id=...)` 合入主工作区。
4. **独立审查与整体验证**：合入后派发只读 `reviewer` / `verifier` 子代理执行审查与回归验证，主对话只呈现精炼结论与改动证据，不灌入冗长原始日志。
