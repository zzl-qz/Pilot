---
requires: [spawn_agent]
---
## 子代理协同
- 跨多模块摸底（>4 个文件或长调用链）、独立审阅或回归验证，优先并行 `spawn_agent` 派只读 `explorer`/`reviewer`/`verifier` 收敛摘要，避免把大量只读源码灌进主上下文；小中范围改动主线直接完成。
- `worker` 改动须核对并用 `merge_agent_worktree` 合入；后台子代理收尾前用 `wait_agents`/`close_agent` 回收。
