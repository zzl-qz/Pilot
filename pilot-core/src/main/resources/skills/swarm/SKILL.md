---
name: swarm
description: 当大型任务需多个并行子代理在独立 Worktree 自主认领任务、借共享消息板同步进展时使用。
command: /swarm
argument-hint: "[大型协作目标、并行分片边界或蜂群协同要求]"
allowed-tools: read_file, list_dir, glob_files, search_text, update_plan, spawn_agent, send_agent_message, wait_agents, merge_agent_worktree, close_agent, swarm_board, git_status, git_diff, run_command
---

# Swarm 蜂群消息板协同

核心原则：**先拆任务板并划定无冲突文件域，再并发派发独立 Worktree 子代理自主认领并通过消息板互通，最后由协调者串行合入与总体验收**。

## 1. 创建可认领任务板
1. 用 `update_plan` 固化阶段计划，锁定共享接口、数据结构与目录归属。
2. 对每个无文件冲突的子切片调用 `swarm_board(action="create_task", title=..., owned_paths=[...])` 发布任务。

## 2. 并发派发并依托消息板互通
1. 并发调用 `spawn_agent(isolation="worktree", background=true, owned_paths=...)` 启动多个成员（单批不超过 4 个）。
2. 每个子代理通过 `swarm_board(action="claim_task")` 原子认领未分配任务，接口变化或阻塞用 `swarm_board(action="post", content="@成员/@coordinator ...")` 同步，完成后调用 `complete_task` 汇报验证结果。
3. 协调者通过 `swarm_board(action="status")` 掌握全局任务与 `@coordinator` 提醒，必要时用 `send_agent_message` 直接纠偏。

## 3. 回收与统一验收
1. 调用 `wait_agents` 回收全部并行子代理。
2. 逐个串行 `merge_agent_worktree` 合入主工作区，运行跨模块编译与测试验证，收尾用 `close_agent` 清理。
