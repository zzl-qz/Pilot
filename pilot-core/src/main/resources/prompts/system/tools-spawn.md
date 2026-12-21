---
requires: [spawn_agent]
---
## 子代理协同
- 小中范围或单一契约改动主线直接完成；跨 ≥4 文件的大模块遵循高杠杆 3 步编排，避免把大量只读源码灌进主上下文：
  1. **跨 ≥4 文件先并行盘清**：用 `spawn_agent(agent="explorer", background=true)` 并行盘清全部兄弟入口、公共 helper 与定向测试脚本，再用 `wait_agents` 回收并建立完整清单。
  2. **互不重叠分片并行改**：3 处以上共享逻辑先抽公共 helper，再按互不重叠 `owned_paths` + `isolation="worktree"` 并行派 `worker` 实施，核对差异后逐个 `merge_agent_worktree` 合入。
  3. **交卷前独立 Verifier**：用 `spawn_agent(agent="verifier", mode="read")` 在新鲜上下文黑盒审计——先做只读代码与覆盖度核查（1-to-1 对照每条需求、全仓查未改兄弟入口、逐行审边界条件与 props/key 匹配），仅在当前版本缺对应验证或需复现可疑 Bug 时再按需跑定向测试，避免把时间耗在重跑刚绿过的慢脚本上；若子代理超步数/失败返回 `resumeAgentId`，直接断点续跑，不要重头重来。
- 后台子代理收尾前务必用 `wait_agents`/`close_agent` 回收。
