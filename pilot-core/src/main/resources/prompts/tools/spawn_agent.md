派生独立上下文子代理执行边界清晰的子任务，仅回传精炼结论与改动摘要。

角色（内置或 `.pilot/agents/<name>.md`）：
- `explorer`：只读调研定位；`reviewer`：只读审查风险；`verifier`：只读运行白名单构建/测试；
- `worker`：模块级独立编码闭环（默认 `writable=true`、`isolation=worktree`；非 Git 自动降级主工作区，勿重试 worktree）。

规则：
- 写子代理推荐传 `owned_paths` 限定可改路径 glob（仍可读全仓）；同轮多只读、`worktree` 或互不重叠 `owned_paths` 写调用自动并发。
- `background=true` 立即返回 `agent_id`，后续用 `send_agent_message` / `wait_agents` / `close_agent` 管理；`worktree` 无改动自动清理，有改动保留分支待合入。
- 已知 1~2 文件可直接改完的步骤由主线直接做，勿滥开子代理。
