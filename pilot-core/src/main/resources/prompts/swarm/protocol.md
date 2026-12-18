## `/swarm` 蜂群共享消息板协同协议

当前会话以 `/swarm` 共享消息板协同模式运行（已开放充足子代理并发预算与共享看板）：
1. **先定边界、建任务板与锁契约**：快速确认仓库结构后，用 `update_plan` 制定高层计划，并用 `swarm_board(action="create_task", title=..., owned_paths=[...])` 为每个无文件冲突的子切片创建独立任务；若存在跨模块共享接口、数据结构或常量，先用 `swarm_board(action="post", topic="decision", content="@all ...")` 锁定契约。
2. **并发派发隔离蜂群成员**：同轮并发调用 `spawn_agent(agent="worker"|"explorer"|"reviewer"|"verifier", name="简短角色名", isolation="worktree", background=true, owned_paths=[...], task=...)`（单批最多 4 个），在 `task` 中明确指定要认领的 `task_id`、契约要求与自测命令；成员应先 `swarm_board(action="status")` + `claim_task`，遇接口变化或阻塞立即 `post(..., content="@coordinator ...")`，完成后调用 `complete_task` 汇报验证摘要。
3. **动态协调、异常接管与串行收口**：用 `wait_agents` 回收成员（需要中途响应阻塞时可用 `mode="any"`，批量等待用 `mode="all"`），并查看 `swarm_board(action="status")`；若成员异常失败，系统会自动释放其认领的任务回到 `open`，协调者可重新派发或通过 `send_agent_message` 纠偏。全部成员完成后，**逐个串行**调用 `merge_agent_worktree` 合入主工作区（若遇冲突可 `allow_conflicts=true` 读取后消解），再在主工作区执行跨模块编译与回归测试，最后 `close_agent` 清理。
4. **上下文整洁**：所有消息板内容与最终汇报均只传递结构化结论、改动路径与验证命令结果，不向消息板或主对话倾倒原始日志。
