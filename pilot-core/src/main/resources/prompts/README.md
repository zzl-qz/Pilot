# prompts 目录规范

> 提示词正文全部维护在这里，Java 代码只引用名字（`PromptLibrary`）。
> 写法总原则：**宁可当场失败，也不要给模型一段破损的提示词**——变量缺失、frontmatter
> 非法都会抛异常，不会静默降级。

## 目录职责

| 目录 | 职责 | 渲染时机 |
| --- | --- | --- |
| `system/` | 系统提示词段落（身份、流程、工具策略、输出格式）；其中 `today`、`memory`、`project-rules`、`plan-context`、`plan-done` 为按需渲染模板，不属于固定注册表段落 | 每次 run 组装进 system，或按需渲染注入 |
| `model/` | 当前模型的补充指引与文本工具调用协议（`text-tool-protocol`） | 按实际厂商与核心工具选择追加到请求副本 system 末尾，或文本工具协议回退时渲染，不写入会话历史 |
| `tools/` | 每个工具的描述，文件名 = `Tool.name()` | 随工具定义每次请求发送 |
| `skills/` | 技能的注入模板（activate：用户显式点名技能时的首条 user 消息） | 显式激活时注入一次 |
| `approval/` | 自动审批守护评审提示词（`guardian`） | Guardian 自动审批决策时渲染 |
| `completion/` | 收尾门自查、代码审查、对抗推演、重构证据与独立验收重试提示词 | 收尾、审查或独立验证阶段按需渲染 |
| `compact/` | 上下文压缩摘要指令及前缀/选区引导头 | 触发上下文压缩时渲染 |
| `plan/` | 计划未完成的自动继续提醒（`continue.md` 保留为预留自动续跑模板，默认关闭） | 自动续跑启用时按需注入 |
| `goal/` | Goal 续轮、编排、防撤销重来、核验审计与 Green Checkpoint 回滚合同 | Goal 外循环按需渲染注入 |
| `loop/` | 停滞纠偏、预算收尾、验证诊断、草稿撤回与失败收尾合同 | 运行时状态机触发，作为临时运行指令注入 |
| `mode/` | 会话交互模式指令（`side-session`、`grill`、`plan`、`pipeline`） | 对应模式开启时拼入 system 提示词 |
| `browser/` | 浏览器内建协议与外部浏览器协作协议（`protocol`、`ego-protocol`） | 浏览器能力启用时注入 |
| `subagent/` | 子代理系统提示、读写隔离规则、恢复任务、Swarm 协作与浏览器子代理模板 | 子代理启动或恢复时渲染 |
| `delegation/` | 主从会话委派派发、干预、看门狗催办与主会话唤醒汇总模板 | 跨会话委派与看门狗巡检时渲染 |
| `context/` | 运行期上下文模板（仓库快照、任务契约与跨会话交接胶囊） | 首条 run、契约维护或会话交接时渲染 |
| `session/` | 会话后置辅助提示词（如 `next-step-suggestion`） | 回合结束生成下一步建议时渲染 |
| `ide/` | IDE 行内编辑系统提示词（`inline-edit`） | IDE 行内编辑请求时渲染 |
| `mapreduce/` | 大规模代码巡检 Map/Reduce 阶段系统提示词（`mapper`、`reducer`） | MapReduce 并行扫描与汇总时渲染 |
| `schedule/` | 定时巡检与自动化任务模板（issue 分诊、PR 草稿、夜间回归、多会话巡检） | 周期调度任务触发时渲染 |
| `surface/` | 各类外部入口的会话系统提示词（Headless CLI、交互式 CLI、ACP 协议） | 对应入口启动会话时渲染 |
| `workbench/` | 工作台文件批注与产物评审评论提交提示词 | 用户在工作台提交批注或评审意见时渲染 |
| `boost/` | 增强协作协议提示词 | 开启对应协议模式时注入 |
| `review/` | 专项评审协议提示词 | 进入评审模式时注入 |
| `swarm/` | 多智能体 Swarm 协议提示词 | 启用 Swarm 协作时注入 |
| `teamwork/` | 团队协作协议提示词 | 启用团队协作模式时注入 |

## 单一出处原则

- 工具的使用细节（参数建议、超时值、错误恢复）**只写在 `tools/<name>.md` 与该工具的参数 description**；
  `system/` 段落只放跨工具的策略约束。
- 同一事实出现在第二处时，删掉一处——收尾门等按需注入的模板允许复述场景语义，
  但不复述具体参数值。
- 运行时纠偏不是新的用户意图；`goal/`、`loop/` 片段应作为临时 runtime 指令注入，
  不得伪装成用户消息长期写进会话历史。

## frontmatter 与段落过滤

`system/` 段落可在文件头声明依赖工具，工具未注册时整段跳过：

```markdown
---
requires: [spawn_agent]
---
```

- 只支持 `requires` 一个键；值支持 `a`、`a, b`、`[a, b]` 三种写法；其他键或格式非法抛异常。
- 能力依赖运行时握手的工具（如 `browser`）对应的段落同样用 `requires` 过滤：能力不可用时，提示词里也不会出现它的用法。
- 独立工具的使用指导分别放在独立段落中（例如 `system/tools-spawn.md` 仅在注册 `spawn_agent` 时注入），避免关闭一个工具时误伤其他工具的指导。
- `system/today.md`、`system/memory.md`、`system/project-rules.md`、`system/plan-context.md`、`system/plan-done.md` 属于按需渲染模板，不属于 `PromptLibrary.SYSTEM_SECTIONS` 固定前缀段落；`plan/continue.md` 保留为预留自动续跑模板。
- **注册表声明优先**：`PromptLibrary.SYSTEM_SECTIONS`（`SystemSection` 记录）里的
  `requiresTools` 是真源，frontmatter 只是阅读标记；两处写一个即可，新段落建议写注册表。
- 段落顺序由注册表 `order` 稀疏分配决定（身份 0 → 策略 100–500 → 输出 9000 →
  约定/日期 10000+ → 计划压轴），新增取区间空隙值。

## 改动检查清单

改 `system/` 段时：

1. 新段落：在 `SystemSection` 注册（order 空隙值），需要过滤的写 `requiresTools`。
2. `PromptLibraryTest` 补对应用例（过滤行为 / frontmatter 解析）。
3. 确认没有把工具细节写进 system 正文（单一出处）。

改 `tools/` 描述时：

1. 文件名必须与 `Tool.name()` 一致，缺失会运行时报「找不到提示词资源」。
2. 参数级建议写在 Java 的 `parameters()` 描述字段里——只写「模型填参时最容易做错的动作」。

## 外部覆盖

`PILOT_PROMPTS_DIR`（或系统属性 `pilot.prompts.dir`）指向的外部目录按同名覆盖
classpath 版本，缺失文件回落；外部文件每次读盘，改完无需重新打包。

当前默认提示词保留原版本。P2 流程候选尚未通过推广门禁，未默认启用；冻结内容位于
[`evaluation/prompt-variants/p2-flow`](../../../../../evaluation/prompt-variants/p2-flow)，
仅在对照评测或明确选择试用时，将 `PILOT_PROMPTS_DIR` 设为该目录的绝对路径。
启用前提、回滚方法与评测报告见[候选说明](../../../../../evaluation/prompt-variants/README.md)。
