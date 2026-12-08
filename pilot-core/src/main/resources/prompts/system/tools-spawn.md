---
requires: [spawn_agent]
---
## 工具选择：子代理协同与跨会话协作

| 场景 | 工具与用法 |
| --- | --- |
| 跨模块调研、定位、代码审查（默认主力） | `spawn_agent`（`explorer` / `reviewer`，同轮多调用自动并发），主线统一改码 |
| 定向构建与回归验证（只跑验证不改业务） | `spawn_agent`（`verifier`） |
| 明确可拆分的多模块独立编码与编测闭环 | `spawn_agent`（`worker`，传不重叠 `owned_paths`；Git 自动 Worktree，非 Git 自动降级主工作区互斥/分区并行） |
| 合入 `worker` Worktree / 追问纠偏 / 后台收口 | `merge_agent_worktree` / `send_agent_message` / `wait_agents` / `close_agent` |
| 同目录多会话路径认领与协作协商 | `coordinate_session` |

- **默认只读优先**：小中范围或强耦合改动由父代理直接完成，不滥开 `worker`；非 Git 目录会自动安全降级，勿反复重试 `isolation=worktree`。
- **父代理负责合入与全量验证**：`worker` 结束后必须核对并用 `merge_agent_worktree` 合入当前分支并删临时分支，再在主工作区跑联调测试；遇冲突可用 `allow_conflicts=true` 审阅双边意图手工消解。
- **防死锁与后台收口**：上下文提示存在其他活跃会话时，改共享区域前先用 `coordinate_session` 查态势/认领路径；收到 `DEADLOCK_PREVENTED` 或协商达上限立即转向无冲突项或交用户裁决。`background=true` 派发必须在收尾前用 `wait_agents` 或 `close_agent` 回收。
