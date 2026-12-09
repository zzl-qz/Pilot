---
name: parallel-teamwork
description: 当跨模块大任务可拆为无冲突文件域并行推进，需编排多角色子代理并统一合入验收时使用。
command: /teamwork
argument-hint: "[跨模块改造目标、并行拆分范围或集成验收要求]"
allowed-tools: read_file, list_dir, glob_files, search_text, update_plan, spawn_agent, send_agent_message, wait_agents, merge_agent_worktree, close_agent, git_status, git_diff, run_command
---

# 多角色并行协作与统一集成 SOP

核心原则：**先锁共享契约、再拆无重叠文件域并行施工、最后由主会话统一合入与联调验收**；绝不为并行而并行导致合并冲突或口径分裂。

## 1. 先判是否适合并行，再拆独占文件域
1. **并行前置门槛**：仅当任务跨越多个相对独立模块、或调研与实施可清晰解耦时才启用并行；小范围单文件改动或强耦合核心重构直接在主会话串行完成。
2. **并行摸底**：大型跨模块任务先派发只读 `spawn_agent(agent="explorer", background=true)` 分域调研，通过 `wait_agents` 回收模块边界、调用链与构建测试命令。
3. **锁定共享契约与白名单**：主代理先定义公共接口、DTO、事件协议与目录边界，用 `update_plan` 固化阶段计划，并为每个写任务划定**严格互不重叠的 `owned_paths` 文件/目录白名单**。

## 2. 按角色精准派单与过程协作
- **`explorer`（只读调研）**：负责定位调用链、配置入口与改动影响面，返回精确 `相对路径:行号`。
- **`worker`（隔离实现）**：必须传 `isolation="worktree"`、`background=true` 与精确 `owned_paths`；派单 `task` 必须写清五项要素：
  1. 明确子目标与共享契约定义；
  2. 允许修改的 `owned_paths` 与严禁触碰的域外文件；
  3. 编码规范、跨平台要求与禁做事项（禁止提交/推送或覆盖共享构建产物）；
  4. 必须在隔离目录自跑通过的定向单测与检查命令；
  5. 交付汇报格式（改动文件清单、核心改动、实跑验证输出与未覆盖风险）。
- **`reviewer`（只读审查）**与 **`verifier`（只读验证）**：用于独立风险复核与只读测试验证，与编码实现解耦。
- 控制单批并发数（不超过 4 个并行子代理）；子代理遇到边界歧义时通过 `send_agent_message` 补充上下文并纠偏。

## 3. 串行合入与主工作区统一验收
1. 调用 `wait_agents` 回收全部后台子代理，逐一检查改动文件是否越界、定向测试是否实跑通过、有无遗留风险。
2. 对已完成的 `worker` 子代理**逐个串行调用 `merge_agent_worktree`** 合入主工作区（先按默认安全检测合入；遇冲突时先核对双方改动意图再消解，严禁盲目覆盖）。
3. 全部合入后，用 `git_status` 与 `git_diff` 审视整体改动一致性，在主工作区运行跨模块编译、联调回归测试与静态检查；收尾用 `close_agent` 清理已结束的子代理。

## 4. 交付检查清单
- [ ] 并行派单前已锁定共享契约，所有 `worker` 的 `owned_paths` 严格互不重叠；
- [ ] 每个 `worker` 均在独立 Worktree 完成实现并附定向自测结果，全部由 `wait_agents` 回收；
- [ ] 所有独立 Worktree 改动已串行合入主工作区，无残留冲突标记或越界脏改动；
- [ ] 主工作区已完成跨模块联调编译、回归测试与检查，并汇总各角色产出与剩余风险。
