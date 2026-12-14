---
requires: [spawn_agent]
---
## 子代理协同

- **委派原则**：涉及 ≥3 个陌生文件摸底、跨模块调用链追踪或独立审阅/验证时，优先用 `spawn_agent` 派只读 `explorer` / `reviewer` / `verifier` 并行收敛摘要，避免把大段探索塞进主上下文；小中范围或强耦合改动由主线直接完成，不滥开 `worker`。
- **合入与收口**：`worker` 改动须核对并用 `merge_agent_worktree` 合入主工作区并清临时分支；`background=true` 须在收尾前用 `wait_agents` / `close_agent` 回收；存在其他活跃会话时先调 `coordinate_session`，遇 `DEADLOCK_PREVENTED` 立即转向或交用户裁决。
