派生独立上下文子代理执行边界清晰的子任务，仅回传精炼结论与改动摘要。

角色（内置或 `.pilot/agents/<name>.md`）：
- `explorer`：只读调研定位；`reviewer`：只读审查风险；`verifier`：只读运行白名单构建/测试；
- `worker`：模块级独立编码闭环（默认 `writable=true`、`isolation=worktree`；非 Git 自动降级主工作区，勿重试 worktree）。

规则：
- 派工时写清目标、禁止项、已定接口、负责路径和可核对的验收条件。依赖尚未确定时先只读调研，等上游交付后再改。同一文件由一个写入者负责。
- 写子代理推荐传 `owned_paths` 限定可改路径 glob（仍可读全仓）；同轮多只读、`worktree` 或互不重叠 `owned_paths` 写调用自动并发。
- `background=true` 立即返回 `agent_id`，后续用 `send_agent_message` / `wait_agents` / `close_agent` 管理；`worktree` 无改动自动清理，有改动保留分支待合入。
- 已知少量文件或共享上游契约的跨模块改动（尤其主工作区已有未提交代码时）由主线直接完成，勿开 `worktree` 子代理（worktree 基于 HEAD，不含主工作区未提交修改）。
