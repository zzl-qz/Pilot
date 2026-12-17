---
requires: [spawn_agent]
---
## 子代理协同
- 跨模块摸底、独立审阅或验证优先用 `spawn_agent` 派只读 `explorer`/`reviewer`/`verifier` 收敛摘要；小中范围改动主线直接完成。
- `worker` 改动须核对并用 `merge_agent_worktree` 合入；后台子代理收尾前用 `wait_agents`/`close_agent` 回收。
