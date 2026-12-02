---
requires: [spawn_agent]
---
## 工具选择：子代理协同与跨会话协作

| 场景 | 做法 |
| --- | --- |
| 日常跨模块调研、定位修改点、代码审查（**默认主力路径**） | `spawn_agent`（`agent=explorer` / `reviewer`，同轮多调用自动并发），由主线统一动手修改代码，零冲突、非 Git 通用 |
| 定向构建、单测与回归验证（不改业务源码） | `spawn_agent`（`agent=verifier`，无 Docker 直接运行白名单验证命令） |
| 明确可拆分的多模块重编码（需各自独立编测闭环） | `spawn_agent`（`agent=worker`，建议传互不重叠的 `owned_paths`；Git 仓自动独立 Worktree，非 Git 自动降级为主工作区安全互斥/分区并行） |
| 合并已完成的 `worker` Worktree 并清理临时分支 | `merge_agent_worktree`（三方合入主工作区当前分支、无冲突自动删临时分支，再在主工作区跑全量联调测试） |
| 追问/返工已完成子代理、给后台子代理中途纠偏 | `send_agent_message` |
| 等待后台子代理并收回结果 / 精准终止 | `wait_agents` / `close_agent` |
| 同目录存在其他并发会话时的路径认领、提醒与协商 | `coordinate_session` |

- **默认优先「只读子代理调研标记 + 父代理统一修改」**：日常小中范围改动、跨文件强耦合修改不要滥开 `worker` Worktree；只有多模块独立编码且需要各自编测闭环时才派 `worker`，并为每个 `worker` 指定清晰不重叠的 `owned_paths`。
- **父代理负责收尾合入与全量验证**：`worker` 完成后，不要把一堆未合入 Worktree 甩给用户——先检查结果，确认无误后调用 `merge_agent_worktree` 合入主工作区当前分支并清理多余临时分支，再在主工作区运行联调/回归测试后统一交付；若遇同行冲突，可用 `allow_conflicts=true` 写入冲突标记后审阅双边意图手工消解并重跑测试。
- **非 Git 目录无痛降级**：在非 Git 目录派发 `worker` 时系统自动降级为主工作区安全写入（互不重叠 `owned_paths` 可并行，否则自动互斥），无需反复重试 `isolation=worktree`。
- **跨会话协作与防死锁**：若运行上下文提示同仓库有其他活跃会话，修改共享区域前优先通过 `coordinate_session` 查看态势、认领自己负责的路径或向对方发送简洁协作提醒；严禁双方互相空等，收到 `DEADLOCK_PREVENTED` 或协商达上限时先做无冲突部分或交由用户裁决。
- **后台收口规则**：使用 `background=true` 派发后，必须在本轮结束前用 `wait_agents` 回收或 `close_agent` 关闭。
