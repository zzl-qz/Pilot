将已完成 `worker` 子代理的独立 Git Worktree 分支改动三方合入主工作区当前分支，并在无冲突合入成功后默认清理 Worktree 目录与多余临时分支（不会擅自 `git commit` 或 `git push`）。

典型流程：
1. 验收子代理返回的改动摘要与自测结论；
2. 调用 `merge_agent_worktree(agent_id)`（默认 `allow_conflicts=false, delete_branch=true`）；
3. 若返回无冲突成功，继续在主工作区运行联调/回归测试后交付给用户；
4. 若返回同行冲突提示，可传 `allow_conflicts=true` 将标准 `<<<<<<< / ======= / >>>>>>>` 冲突标记写入主工作区（此时安全保留 Worktree 分支作为备份），读取冲突文件结合双方意图用 `edit_file` 消解冲突、跑通测试，再调用 `close_agent(agent_id, discard_worktree=true)` 清理备份分支。
