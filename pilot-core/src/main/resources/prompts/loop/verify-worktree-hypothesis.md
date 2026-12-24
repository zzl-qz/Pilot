[Worktree 分支猜想建议] 同一失败签名（{{signature}}）已连续失败 {{sameSignatureStreak}} 次，当前支持隔离 Worktree 子代理：
- 建议用 `spawn_agent(isolation="worktree", ...)` 并行验证 2 个独立替代假设，避免在已污染的当前上下文中继续微调死循环；
- 仅合入实测通过的最小修复，未通过假设分支直接丢弃。
