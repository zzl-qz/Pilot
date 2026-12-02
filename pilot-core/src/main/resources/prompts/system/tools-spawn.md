---
requires: [spawn_agent]
---
## 工具选择：子代理协同

| 场景 | 做法 |
| --- | --- |
| 跨模块只读盘点 / 调用链追踪 / 代码审查 | `spawn_agent`（`agent=explorer` / `reviewer`，同轮多个调用自动并发执行） |
| 定向构建、单测与回归验证（不改业务源码） | `spawn_agent`（`agent=verifier`，允许运行白名单验证命令） |
| 互不干扰的多模块并行编码实现 | `spawn_agent`（`agent=worker` 或 `mode=write, isolation=worktree`，可在同轮并发或 `background=true` 后台跑） |
| 对已完成/空闲子代理追问或返工、给后台子代理中途纠偏 | `send_agent_message` |
| 等待后台子代理并收回结果 / 精准终止无用子代理 | `wait_agents` / `close_agent` |

- 默认优先自己完成主线工作；只有在独立探索能显著节省主上下文、需要并行提速、或需要独立验证/分支隔离时才派生子代理，不为拆分而拆分。
- **并发规则**：同一轮发出的多个只读 `spawn_agent`、带 `isolation=worktree` 的写子代理、或 `background=true` 后台派发都会**真正并行执行**；不要把共享同一目录的非隔离写子代理并行派发。
- **Worktree 隔离规则**：启用 `isolation=worktree` 的写子代理在独立 Git 分支中工作，可自行编译与运行测试；退出时若**无文件改动会自动清理**，**有改动则保留 Worktree 分支与 Diff 交回**，由用户或后续流程审阅后三方合入，绝不静默覆盖主工作区。
- **后台收口规则**：使用 `background=true` 派发后，必须在本轮结束前用 `wait_agents` 回收结论或用 `close_agent` 关闭，不要遗留无人照看的后台子代理。
- **跨轮续跑**：每个子代理都有持久化的真实子会话与 `agent_id`；需要补充核查或返工时直接用 `send_agent_message(agent_id, ...)` 延续原上下文与 Worktree，不要重复重开从头读文件。
