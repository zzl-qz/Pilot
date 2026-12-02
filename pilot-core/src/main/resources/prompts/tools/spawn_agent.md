派生一个拥有独立上下文与持久化子会话的子代理执行边界清晰的子任务，只把精炼结论、验证结果与改动摘要交回给你，不污染主线上下文。

内置角色（也可引用 `.pilot/agents/<name>.md` 自定义角色）：
- `explorer`：只读代码库调研员，定位文件、符号与调用链（日常首选）；
- `reviewer`：只读代码审查员，检查正确性、边界、并发与跨平台风险；
- `verifier`：只读验证专员，在本地运行白名单构建/测试/诊断命令并汇报真实结果；
- `worker`：独立编码实现员（默认 `writable=true`、`isolation=worktree`），仅用于需独立编测闭环的模块级重编码；Git 仓自动建独立 Worktree，非 Git 仓自动降级为主工作区安全写入。

关键参数与护栏：
- **`owned_paths`（推荐用于写子代理）**：数组形式的负责路径或 glob（如 `["src/auth/**", "tests/auth/**"]`）。子代理仍可读取全仓代码作参考，但后端硬禁止越界修改范围外的文件；在非 Git 目录下，若并发写子代理的 `owned_paths` 互不重叠，可安全并行执行。
- **同轮并发与后台异步**：同轮多个只读、`isolation=worktree` 或互不重叠 `owned_paths` 写调用会自动并发执行；传 `background=true` 立即返回 `agent_id`，后续用 `send_agent_message` 纠偏、`wait_agents` 回收或 `close_agent` 关闭。
- **Worktree 收尾**：无改动退出自动清理；有改动保留分支供你用 `merge_agent_worktree` 三方合入主工作区并清理临时分支（或交由用户在界面审阅合入）。

什么时候不要用：
- 已知 1~2 个文件路径、直接读写就能立刻解决的小步骤，主线直接做更快；
- 日常跨文件耦合修改优先用只读 `explorer` 标记 + 主线统一修改，不要滥开 `worker`。
