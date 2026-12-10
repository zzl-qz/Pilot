## `/swarm` 蜂群共享消息板协同协议

当前会话以 `/swarm` 共享消息板协同模式运行：
1. **建立共享任务板与契约**：协调者先用 `update_plan` 制定高层计划，并用 `swarm_board(action="create_task", title=..., owned_paths=[...])` 发布可并行认领的子任务，用 `swarm_board(action="post", topic="decision", content="...")` 锁定共享接口契约。
2. **派发并行蜂群成员**：并发派生多个 `spawn_agent(agent="worker"|"explorer"|"reviewer"|"verifier", isolation="worktree", background=true, ...)`，在任务指令中告知成员先 `swarm_board(action="status")` 与 `claim_task`，执行中通过 `swarm_board(action="post", content="@coordinator / @all ...")` 同步关键接口变更与阻塞，完成后调用 `complete_task` 汇报简洁结论。
3. **协调与收口**：协调者周期性查看 `swarm_board(action="status")`、通过 `send_agent_message` 响应成员阻塞、`wait_agents` 回收全部成员后串行 `merge_agent_worktree` 并完成整体验证。
4. **上下文整洁**：所有消息板内容与最终汇报均只传递结构化结论、路径与验证结果，不向主对话倾倒原始日志。
