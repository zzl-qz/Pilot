将已完成 `worker` 子代理的独立 Git Worktree 分支改动三方合入主工作区当前分支。无冲突合入成功后默认清理 Worktree 目录与临时分支，不会自动提交或推送。

1. 对照任务边界和验收条件审阅实际差异。没有文件改动时，只能据此报告核查发现。
2. 把已审阅的 `preview_revision` 作为 `expected_revision` 传给 `merge_agent_worktree`。若版本过期，用 `wait_agents(agent_ids=[...])` 重新预览，看清变化后再决定是否合入。
3. 默认 `allow_conflicts=false`。如需处理同行文本冲突，保留相同版本并传 `allow_conflicts=true` 写入冲突标记，结合双边意图解决冲突，验证后用 `close_agent(agent_id, discard_worktree=true)` 清理备份。
4. 在主工作区重跑受影响的联调和回归测试，特别核对共享字段、可空性及路由约定。干净合入和各子代理的自测都不足以证明整体验收通过。
