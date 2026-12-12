# Pilot 模型适配与实测记录

2026 年 12 月 12 日，起点 `ac73f246d4713cabf14795621609f0e2fd12725c`。本次改动保留本地执行、原默认模型、凭证、权限审批和工具预算。旧版已具备多协议、模型发现、按轮设置、本地压缩和真实工具执行，本次专门修复模型选择与实际请求不一致、跨轮丢失、错误重试与误报完成。

## 先看结果

| 问题 | 旧版 | 候选版 | 证据性质 |
| --- | ---: | ---: | --- |
| 94 次模拟请求中漏传所需历史思考 | 58 | 0 | 本机真实后端对模拟模型，8 个会话 |
| 94 次模拟请求中厂商参数不符 | 73 | 0 | 与上一行有重叠，不相加 |
| 首轮 6 个真实任务通过外部测试 | 6 | 6 | 用户配置的 DeepSeek Flash，独立复跑原始测试 |
| 首轮 6 个真实任务同时满足验收、场景和正常收尾 | 5 | 5 | 各有一次触及试验请求上限 |
| 两个分歧场景反向加测 | 2/2 | 2/2 | 只针对前端与长任务，不扩展到总体成功率 |

**可以确认协议错误已在这些夹具中消失。真实小样本没有证明任务成功率、首字延时或成本改善。** 真实 GPT 中转、GLM 和另外七家缺少可用的本地配置，本轮没有替用户创建账号、写入密钥或拿其他模型的结果替代。

## 来源、已有基础和取舍

以下源码均锁定到完整提交，许可证已经核对。Pilot 独立编写 Java、TypeScript 适配和测试，不引入上游 SDK、账号头、遥测或远端托管服务。

| 对照来源 | 可核实的做法 | Pilot 之前的缺口及本轮选择 | 回归证据 |
| --- | --- | --- | --- |
| [DeepSeek Harness / dsh](https://github.com/deepseek-ai/deepseek-harness/tree/741a7ae1a55f760398cf93ae3fd9dbd97cb07e90) `741a7ae1a55f760398cf93ae3fd9dbd97cb07e90` · [MIT](https://github.com/deepseek-ai/deepseek-harness/blob/741a7ae1a55f760398cf93ae3fd9dbd97cb07e90/LICENSE) | [请求序列化](https://github.com/deepseek-ai/deepseek-harness/blob/741a7ae1a55f760398cf93ae3fd9dbd97cb07e90/packages/llm/llm-deepseek/src/serialize.ts)、[来源与块顺序](https://github.com/deepseek-ai/deepseek-harness/blob/741a7ae1a55f760398cf93ae3fd9dbd97cb07e90/packages/llm/llm-deepseek/src/replay.ts)、[前缀绑定](https://github.com/deepseek-ai/deepseek-harness/blob/741a7ae1a55f760398cf93ae3fd9dbd97cb07e90/packages/llm/llm-pi-ai/src/prefix-binding.ts)、[本地压缩](https://github.com/deepseek-ai/deepseek-harness/blob/741a7ae1a55f760398cf93ae3fd9dbd97cb07e90/packages/compaction/compaction-basic/README.md) | 已有三种客户端。原 Chat 默认在新用户轮丢弃旧思考，遇拒绝还可能填占位。现按原路由保留可回放的真实块，缺失给出恢复指引。没有把所有网关改为 Messages。dsh 的前缀签名属于特定适配链，Pilot 校验来源和对应输出摘要，未实现对任意先前输入逐字节绑定 | `DeepSeekParametersTest`、`CacheWireTest`、`ProviderSwitchReplayTest` |
| [ZCode](https://github.com/zai-org/ZCode/tree/82a618d43999f50b22115cfba5d602ec2c6b9e8b) `82a618d43999f50b22115cfba5d602ec2c6b9e8b` · [Apache-2.0](https://github.com/zai-org/ZCode/blob/82a618d43999f50b22115cfba5d602ec2c6b9e8b/LICENSE) | [站点配置](https://github.com/zai-org/ZCode/blob/82a618d43999f50b22115cfba5d602ec2c6b9e8b/config/provider/zcode-builtin.json)、[选项映射](https://github.com/zai-org/ZCode/blob/82a618d43999f50b22115cfba5d602ec2c6b9e8b/packages/model-option-map/src/option-maps.ts)、[历史规范化](https://github.com/zai-org/ZCode/blob/82a618d43999f50b22115cfba5d602ec2c6b9e8b/apps/zcode-cli/packages/adapters/src/model/reasoning-history-normalization.ts)、[请求变换](https://github.com/zai-org/ZCode/blob/82a618d43999f50b22115cfba5d602ec2c6b9e8b/apps/zcode-cli/packages/adapters/src/model/transform.ts) | 原设置不能选 GLM。现独立识别品牌、站点和协议，按代际投影，保留 Coding Plan 路径和用户显式预算。没有复制旧容量默认值，也不改写会话原文 | `GlmParametersTest`、`ModelCapacityTest`、`ModelRuntimeSettingsTest` |
| [Pi](https://github.com/earendil-works/pi/tree/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2) `8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2` · [MIT](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/LICENSE) | [模型覆盖与 thinkingLevelMap](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/coding-agent/docs/models.md)、[Chat 兼容策略](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/ai/src/api/openai-completions.ts)、[跨模型历史](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/ai/src/api/transform-messages.ts)、[流结束语义](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/ai/src/utils/event-stream.ts) | 原来 UI 与多个客户端独立决定档位。现在用 `ModelAdapter` 统一目录、可选档位及投影，明确识别主机，绑定协议、模型、凭证摘要和输出。各协议保留原有流解析，统一向 `ModelResponse` 交付有效终态。中断恢复只持久化用户选择，未迁入 Pi 的认证或插件运行时 | `ModelAdapterTest`、`ProviderSwitchReplayTest`、`LaunchOptionsTest`、`RunSnapshotServiceTest` |
| [OpenAI Codex](https://github.com/openai/codex/tree/640a5d9e2442628656617620ff45059c2c2aacc2) `640a5d9e2442628656617620ff45059c2c2aacc2` · [Apache-2.0](https://github.com/openai/codex/blob/640a5d9e2442628656617620ff45059c2c2aacc2/LICENSE) | [模型描述](https://github.com/openai/codex/blob/640a5d9e2442628656617620ff45059c2c2aacc2/codex-rs/models-manager/src/model_info.rs)、[请求与传输回退](https://github.com/openai/codex/blob/640a5d9e2442628656617620ff45059c2c2aacc2/codex-rs/core/src/client.rs)、[流终态](https://github.com/openai/codex/blob/640a5d9e2442628656617620ff45059c2c2aacc2/codex-rs/codex-api/src/sse/responses.rs)、[压缩](https://github.com/openai/codex/blob/640a5d9e2442628656617620ff45059c2c2aacc2/codex-rs/core/src/compact.rs)、[共享与独占执行](https://github.com/openai/codex/blob/640a5d9e2442628656617620ff45059c2c2aacc2/codex-rs/core/src/tools/parallel.rs) | 已有 `store=false`、密文信封、只读并行与写操作互斥。本轮加密文项和工具顺序校验、完整快照与稀疏终态区分、输出后的重放保护。继续保留本地压缩、工具延迟加载及精确编辑，不为未知中转强制开启原生压缩、工具搜索或 WebSocket | `OpenAiResponsesReplayTest`、`MeteredModelClientTest`、`ProviderReplayFixtureTest`、`AgentLoopTest` |
| [Google Antigravity 公开验收指南](https://antigravity.google/docs/learn/verification-and-guardrails/) | 真实交互、独立复核、验收证据与权限边界 | 把成功终态、场景实际触发和原始测试通过分开计数。Chromium、Electron 分开操作，核对截图、错误提示和页面溢出。前端模型题另做外部代码测试。仅参考公开行为，对其内部实现不作推断 | `model-trial.mjs`、`request-usage-smoke.mjs`、`model-discovery-smoke.mjs` |

## 运行策略与兼容矩阵

- 在设置的「模型协议与请求设置」查看实际协议、实际力度和拒绝字段。消息明确指定的力度优先于该模型保存的值，按可用档位转换。手动协议优先，完整地址保留原路由，未锁定时再用探测、官方精确规则或保守的 Chat。模型名相同不代表中转能力相同。仅切换本地搜索策略不会主动探测。
- 运行参数按地址和模型保存。可选字段仅在确实发出且 HTTP 400 或 422 明确拒绝时降级，按端点、协议、模型、凭证摘要隔离。拒绝缓存最多 128 项，期限 30 分钟，保存设置可重新尝试。模型原生联网能力继续使用独立的发现缓存。读取设置不新增付费探测。超时、取消、鉴权、余额不足不作为字段不支持的证据。
- 请求冻结所选客户端和参数。工具禁用时若不能可靠传达 `tool_choice`，不保留能重新启用工具的声明。重复工具 ID 且内容相同只产生一次调用，同一 ID 载荷冲突、索引冲突、无完整终态或不完整参数阻止执行。协议明确允许的空参数与缺失参数分开处理。旧 Chat 无来源的普通文本思考保留兼容，来源不可证明；旧签名或密文不会当成其他协议的思考原文。
- 模型回放按消息而非按界面摘要处理。密文或签名绑定到来源，正文或工具被改写后，旧结构化输出不再参与重放和预算。消息排队、编辑、等待工作区、手动恢复和自动续跑沿用预设、力度与 `/boost`。旧检查点没有选择信息时沿用兼容路径；检查点不复制凭证。
- 缓存命中、明确零命中、未报告三者分开。处理混合厂商计数时避免重复加总。调试转储遮盖原始思考、密文及签名。重试尊重服务端冷却，下限内不会抢跑；剩余预算不足时终止或沿用原有备用模型策略。等待期间可检查取消和纠偏消息。保持原重试次数与默认输出预算。

| 模型与路由 | 实际发送或限制 | 覆盖证据 |
| --- | --- | --- |
| DeepSeek Flash、V4 Flash、V4 Flash Vision Exp、V4 Pro | [Chat 思考档位](https://api-docs.deepseek.com/guides/thinking_mode/) 为关闭、低、高、最高。已核验版本自动为高，最高保留 `max`。工具请求全历史原文回放，工具消息的空正文用空字符串，不伪造缺失思考。[工具选择](https://api-docs.deepseek.com/guides/tool_calls/) 只在符合条件时发送，禁用保持禁用，思考时不发送冲突采样参数 | Chat 有真实小样本，JSON、流式和异常由夹具覆盖 |
| DeepSeek Messages 与 Responses | [Messages](https://api-docs.deepseek.com/guides/anthropic_api/) 使用 `thinking.type` 和 `output_config.effort`，允许经过验证的无签名思考块。[Responses](https://api-docs.deepseek.com/guides/responses_api/) 使用 `reasoning.effort` 与原生推理项。保留手选协议 | 模拟服务，包括稀疏完成帧 |
| 智谱、Z.ai 普通 API 与 Coding Plan | `/api/paas/v4`、`/api/coding/paas/v4`、`/api/anthropic` 等路径单独解析。[GLM 4.5–5.1](https://docs.z.ai/guides/capabilities/thinking-mode) 以开关为主，4.6 起按型号启用[工具流](https://docs.z.ai/guides/capabilities/stream-tool)，4.7 起 Chat 保留思考时发送 `clear_thinking=false`。[5.2](https://docs.z.ai/guides/llm/glm-5.2) 关闭、高、最高，[5.3](https://docs.z.ai/guides/llm/glm-5.3) 和 [5.4](https://docs.z.ai/guides/llm/glm-5.4) 低、高、最高，要求关闭时实际为低。Messages 使用独立字段。自定义 Responses 走通用兼容档位 | 模拟服务；[套餐类错误](https://docs.z.ai/api-reference/api-code) 仅在确认 GLM 和错误码时分类 |
| OpenAI、Codex 与中转 | [GPT-5](https://developers.openai.com/api/docs/models/gpt-5) 与 [5.1](https://developers.openai.com/api/docs/models/gpt-5.1) 最高到 high。[5.3 Codex](https://developers.openai.com/api/docs/models/gpt-5.3-codex) 最低 low，最高 xhigh。[5.4](https://developers.openai.com/api/docs/models/gpt-5.4) 支持 none 到 xhigh，[5.6](https://developers.openai.com/api/docs/models/gpt-5.6) 与 [6 Sol](https://developers.openai.com/api/docs/models/gpt-6-sol) 支持 max，6 Sol 的 Chat 带工具只允许关闭。[6.3 Astra](https://developers.openai.com/api/docs/models/gpt-6.3-astra) 固定力度为 low 至 max。完整中转 URL 不按别名改路由 | 伪流式 JSON、交错项、空摘要、单条损坏密文、重传、断线、预算截断均有夹具；没有真实 GPT 中转账号数据 |
| Claude 与 Gemini | Claude 按模式选择自适应或固定预算，带签名块按来源及次序回放。Gemini 保留现有模式与预算控件，签名及明文均隔离，[用量](https://ai.google.dev/api/generate-content) 为零与缺失分开 | 线级回放、切换与旧记录兼容 |
| 其他七家 Chat | 见下方专项矩阵，完整路径和查询参数优先。未知主机默认通用，也可显式选择厂商 | 目录、请求体与本机回环 |

### 容量和作用范围

[DeepSeek 模型列表](https://api-docs.deepseek.com/api/list-models/)及[图像说明](https://api-docs.deepseek.com/guides/vision/)对应的正式端点按 1,048,576 上下文和 393,216 输出上限约束，Flash 使用单图预算和 600 张上限。GLM 5.2–5.4 按 1,000,000 / 128,000 上界处理，[4.7](https://docs.z.ai/guides/llm/glm-4.7) 为 200,000 / 128,000。只在核验的 HTTPS 主机、端口、路径和型号上采用。继续保留更小的用户预算，默认输出预留 16,000。系统、工具和 ID、历史推理、附件和输出预留参与预算。文本模型遇到本轮必需图片时明确报错，旧图以提示投影。未新增视频、Files API 或上传存储。

[OpenAI 缓存](https://developers.openai.com/api/docs/guides/prompt-caching)的显式键仅对已经允许的路由与版本启用，较新模型按服务端默认处理。遵循[无状态推理回放](https://developers.openai.com/api/docs/guides/reasoning)校验输出项和密文。未对未知中转假定支持[原生压缩](https://developers.openai.com/api/docs/guides/compaction)、严格 schema、并行工具参数、verbosity 或供应商原生延迟工具。没有改写所有模型的通用系统提示，也没有未经对照调整工具数量、自动提高推理力度或引入跨会话调度器。

## 真实模型与外部验收

首轮按任务交替顺序，前端与长任务第二次交换顺序。设置、夹具字节、任务提示、初始失败、模型别名、运行时和额度逐对核对。每项首轮只做一次，加测只选择首轮正常收尾情况不同的两项。这是按问题选取的小样本，不能做统计显著性比较。所有对照都在独立目录里执行，外部验收从干净夹具重新取测试，要求测试文件不变。没有把脚本化参考解计入模型能力。

| 版本 | 后端 JAR 的 SHA-256 | 说明 |
| --- | --- | --- |
| A | `2408ef76f532c6f2e3dde1329ce9446ffcefc5685c808887cc406f501f3ea63c` | 已验收的 `ac73f246` |
| B | `689e0556d679f14356a61816b87a27291b1f7eee8ea516e6c555a7044dc35b10` | 开发中的候选包。后续还修复了稀疏流、空终态、暂停恢复、手动选项与竞态。最终 JAR 另作回环和恢复验证，未把候选包数据当成最终二进制的实测值 |

[定向试验执行器](harness/model-trial.mjs)复用 [harness](harness/README.md) 的任务、目录准备和运行记录。以 Java 25、Node 22.23.1 在 macOS 运行。隔离的回环代理只转发固定 DeepSeek 官方 Chat 路径，凭证只在向官方发请求时使用。代理和 JAR 之间是临时标识，报告只记录计数和摘要。实际发送 `deepseek-flash`、`high`、单请求最多 2,048 输出 token。每项上限 12 次请求与 180 秒，长任务 18 次与 240 秒。此处为试验限额，不改变产品默认值。固定相同合成项目、审批规则和命令权限，未将 Pilot 仓库、真实会话或配置发送给模型。

### 请求、工具和耗时

| 版本 | 样本 | 外部通过 | 完整成功 | 误报完成 | 后端记账 | 转发尝试 | 模型重试 | 工具调用 | 工具错误 | 执行合计秒 |
| --- | --- | --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| A | 首轮 | 6/6 | 5/6 | 0 | 69 | 68 | 1 | 72 | 7 | 115.895 |
| A | 加测 | 2/2 | 2/2 | 0 | 29 | 29 | 1 | 23 | 4 | 57.228 |
| A | 合并 | 8/8 | 7/8 | 0 | 98 | 97 | 2 | 95 | 11 | 173.123 |
| B | 首轮 | 6/6 | 5/6 | 0 | 74 | 73 | 1 | 76 | 10 | 114.018 |
| B | 加测 | 2/2 | 2/2 | 0 | 24 | 24 | 0 | 22 | 2 | 43.642 |
| B | 合并 | 8/8 | 7/8 | 0 | 98 | 97 | 1 | 98 | 12 | 157.66 |

每版有 1 次请求被试验额度拦在代理本地。A 的首次前端任务和 B 的首次长任务虽然代码通过外部测试，终态仍为失败，已按失败计。A 两次、B 一次等待上游超时后恢复。B 的跨文件任务有一次 `apply_patch` 被隔离规则拒绝，改用允许的工具完成。工具错误包含按题意触发的失败、权限拒绝等。真实端点的纯参数错误未独立分类，记为未知，回环的参数错误计数另列。误报完成指服务端状态为完成但外部测试失败。

| 版本 | 样本 | 有用量的请求 | 输入 | 输出 | 其中推理 | 缓存读 | 缓存未命中 | 首包 ms | 首段正文 ms | 首个工具增量 ms |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| A | 首轮 | 67/68 | 844298 | 19141 | 5183 | 779520 | 64778 | 164 (67) | 469 (14) | 604.5 (56) |
| A | 加测 | 28/29 | 383164 | 9475 | 1807 | 354560 | 28604 | 197 (28) | 609 (7) | 580 (21) |
| A | 合并 | 95/97 | 1227462 | 28616 | 6990 | 1134080 | 93382 | 183 (95) | 486 (21) | 580 (77) |
| B | 首轮 | 72/73 | 897666 | 17892 | 4296 | 842880 | 54786 | 177.5 (72) | 626 (12) | 620 (61) |
| B | 加测 | 24/24 | 328567 | 8940 | 1569 | 300288 | 28279 | 194.5 (24) | 659.5 (6) | 543.5 (18) |
| B | 合并 | 96/97 | 1226233 | 26832 | 5865 | 1143168 | 83065 | 181 (96) | 629 (18) | 607 (79) |

延迟列为按真实请求计的中位数，括号内是实际观察次数。从代理开始向上游发出请求，计到首个响应数据行、首段非空正文、首个工具增量。无对应事件的请求不参与那一列，不能把正文首段当作用户等待完整任务的时间。各 token 列只加总实际返回的用量，缺报不填零，推理已包含在输出中。未收到实际账单或逐次成本，**费用未知**。两版均未调整提示主体、默认工具集或真实请求并发度。本次没有将用量变化归因给某一字段。

<details>
<summary>逐次样本与任务指纹</summary>

| 顺序 | 场景 | 通过测试数 | 收尾 | 转发 | 工具 | 工具错误 | 重试 | 秒 | 有用量 | 输入 | 输出 | 其中推理 | 缓存读 | 缓存未命中 |
| --- | --- | ---: | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| A-single | 单文件修复 | 3 | 通过 | 10 | 9 | 1 | 0 | 16.324 | 10 | 102677 | 2600 | 1288 | 86912 | 15765 |
| B-single | 单文件修复 | 3 | 通过 | 11 | 10 | 1 | 0 | 13.768 | 11 | 112007 | 1886 | 534 | 105728 | 6279 |
| B-cross | 跨文件调整 | 4 | 通过 | 12 | 17 | 2 | 0 | 17.013 | 12 | 145877 | 3179 | 517 | 139520 | 6357 |
| A-cross | 跨文件调整 | 4 | 通过 | 10 | 15 | 0 | 0 | 13.319 | 10 | 123598 | 2260 | 111 | 117632 | 5966 |
| A-chinese | 中文定位 | 5 | 通过 | 8 | 8 | 1 | 0 | 12.938 | 8 | 109741 | 2263 | 619 | 102784 | 6957 |
| B-chinese | 中文定位 | 5 | 通过 | 10 | 8 | 1 | 1 | 22.191 | 9 | 123863 | 2093 | 417 | 116352 | 7511 |
| B-frontend | 前端重试 | 6 | 通过 | 11 | 13 | 2 | 0 | 20.491 | 11 | 149634 | 3972 | 1315 | 140288 | 9346 |
| A-frontend | 前端重试 | 6 | 额度内未收尾 | 12 | 14 | 2 | 0 | 20.223 | 12 | 172249 | 4122 | 1028 | 161280 | 10969 |
| A-recovery | 工具失败恢复 | 4 | 通过 | 12 | 13 | 2 | 1 | 20.393 | 11 | 123731 | 1937 | 336 | 118016 | 5715 |
| B-recovery | 工具失败恢复 | 4 | 通过 | 11 | 13 | 2 | 0 | 13.564 | 11 | 126018 | 1981 | 283 | 120704 | 5314 |
| B-long | 纠偏与压缩 | 5 | 额度内未收尾 | 18 | 15 | 2 | 0 | 26.991 | 18 | 240267 | 4781 | 1230 | 220288 | 19979 |
| A-long | 纠偏与压缩 | 5 | 通过 | 16 | 13 | 1 | 0 | 32.698 | 16 | 212302 | 5959 | 1801 | 192896 | 19406 |
| A-frontend-r2 | 前端重试 | 6 | 通过 | 11 | 11 | 2 | 0 | 20.676 | 11 | 155534 | 3993 | 781 | 145280 | 10254 |
| B-frontend-r2 | 前端重试 | 6 | 通过 | 8 | 11 | 1 | 0 | 13.420 | 8 | 111872 | 2766 | 386 | 103040 | 8832 |
| A-long-r2 | 纠偏与压缩 | 5 | 通过 | 18 | 12 | 2 | 1 | 36.552 | 17 | 227630 | 5482 | 1026 | 209280 | 18350 |
| B-long-r2 | 纠偏与压缩 | 5 | 通过 | 16 | 11 | 1 | 0 | 30.222 | 16 | 216695 | 6174 | 1183 | 197248 | 19447 |

| 任务 | 初始夹具 SHA-256 前 16 位 | 提示与纠偏 SHA-256 前 16 位 |
| --- | --- | --- |
| 单文件修复 | a10b5cac042a9c50 | ad5ac416c036adb3 |
| 跨文件调整 | 7bc506d5c30cbcc6 | 009c1a584ea02222 |
| 中文定位 | fc41906d73c2f0ef | 7c1760f6108e8ff5 |
| 前端重试 | 30b3e1283cd8f359 | 44e45ddf5b65cb32 |
| 工具失败恢复 | ad43ec0f50b84229 | 27a8f02ad616b4be |
| 纠偏与压缩 | 70bd425c6532545b | c9e8304cd6781ace |

测试复用夹具原有断言，没有隐藏测试。跨文件题验收覆盖格式输出，无法据此断言内部复用方式最优。前端题验证生成的页面内容与重试入口，未在该合成题操作真实浏览器。长任务包含中途纠偏和主动压缩。六组评分与两组加测都核对了试验记录的任务与夹具指纹、原始测试是否改变、场景触发和最终状态。
</details>

## 回环、前缀和交付门禁

[连续性验证](../scripts/verify-model-continuity.mjs)启动真实 Pilot 服务与本机模型端点。两次均为 8 个会话、94 个请求、94 条账本、81 次工具调用。DeepSeek Flash 连续 52 次文件操作后重启并继续 1 次。故障注入包括 1 次断线与 1 次明确的参数拒绝，均能恢复。8 次缺用量被标为估算，空转、工具实参错误、纠偏错误均为 0。同名模型从不同中转进入时默认保持通用。模拟测试的零错误范围只限脚本断言。

Flash 场景 56 个载荷有 55 组相邻前缀。A 的最短和平均相同字节数为 12,148 和 22,096，B 分别为 12,148 和 22,512。平均数随回传的历史长度变化。它衡量请求体首个差异位置，不能替代服务端缓存读数。另由 `PromptPrefixByteStabilityTest`、`CacheWireTest` 检查系统、工具与临时提示的序列化边界。

### 验证记录与复现入口

| 检查 | 结果 |
| --- | --- |
| JDK 25，`sh mvnw -o -B -ntp verify` | 构建通过，3,558 项中 3,541 通过、17 跳过、0 失败或错误，用时 6 分 34 秒。按项目默认规则检查 Spotless 与 Checkstyle，未跳过整个测试模块 |
| `node scripts/quality-gate.mjs --base ac73f246` | 68 个受检 Java / TypeScript 文件，新增违规 0；基线违规未计入 |
| 前端 `npm run test:unit` 与 `npm run typecheck` | 908/908，类型检查通过。包含旧后端回退与模型菜单 |
| `node scripts/gen-schema.mjs --check` 与 `node scripts/quality-sync.mjs` | 7 份生成文件一致，质量配置一致 |
| 评测、桌面与打包的 Node 测试 | 234 通过，0 失败，1 项需 Windows NTFS 实机的用例跳过 |
| Chromium 与 Electron 的 `request-usage-smoke.mjs`、`model-discovery-smoke.mjs` | 本机模拟服务，覆盖旧响应、新厂商、实际力度、拒绝提示、重置、跨源清除未保存密钥、错误反馈、窄屏与深浅主题。复查 390 与 768 像素截图。脚本检查页面异常和横向溢出，未系统捕获所有控制台错误或静态资源 404 |
| 最终 JAR，`node scripts/verify-model-capabilities.mjs` | 通过。验证自动探测、凭证与模型变化触发重验、状态读取复用缓存、切本地搜索和完整 Chat 路径不会另行探测 |
| 最终 JAR，`node scripts/verify-model-continuity.mjs` | 通过。重跑 94 次请求、81 次工具，参数、推理、工具关联与纠偏均无违例 |
| 最终 JAR，`node evaluation/harness/recovery-smoke.mjs` | 通过。两个并发会话、硬中断、恢复已批准计划、已完成的写操作不重复、事件游标回放无丢失或重复 |

平台范围为 macOS 本机 Java、Node、Chromium、Electron。跨平台实现使用 JDK/Node 标准文件、临时目录、URI 和进程接口，按操作系统处理环境变量与 Java 可执行文件，保留含空格的路径和 Unicode。主机精确匹配、路由切换、失败重试、断流、错误码与凭证轮换为模拟验证。未在 Windows 或 Linux 实机运行，不对三平台完整兼容作结论。

验证边界包括尚未对真实中转校准 GPT 协议选项、原生能力及上下文容量，未对真实 GLM 校准多模态和工具选择，未做多轮跨供应商真实质量排序、价格对账或提示词单变量扩量。后续更适合先用相同任务、档位和额度验证实际中转，再依据工具误选、复读或过早收尾的记录决定是否改动专属提示和可见工具集。

最终回环与恢复验证使用的服务端 JAR SHA-256 为 `71235fc1c9a44a27cd62d4b6f8e4fd60c1ba70d4142b71199887adbd697ce8fb`。

## 新增七家 Chat 供应商的路由明细

比对版本为 [earendil-works/pi 8d3d0b4](https://github.com/earendil-works/pi/tree/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2)，采用 [MIT 许可](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/LICENSE)。Pilot 独立实现了与现有客户端直接相关的行为。

| Pi 的机制 | Pilot 的取舍 |
| --- | --- |
| [按提供方登记、查找和刷新模型](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/ai/src/models.ts#L408-L500) | 设置页使用固定供应商清单。用户可手动选厂商，也可从已配置端点获取模型 ID。实际参数由厂商、协议和型号共同决定。未引入后台批量刷新、凭证发现或第三方插件加载。 |
| [模型档位](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/ai/src/providers/model-schema.ts#L14-L23)和[兼容字段声明](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/ai/src/providers/compat-schema.ts#L197-L294) | 设置页的选项与请求共用一套档位表。对已识别但不支持关闭思考的型号，旧配置中的关闭值映射到最低支持档。未根据模型名称猜测中转站支持的字段、上下文上限或计价。 |
| [Chat 参数随供应商调整](https://github.com/earendil-works/pi/blob/8d3d0b452c1f4fabe4bdd277df1a5dc616523fc2/packages/ai/src/api/openai-completions.ts#L761-L853) | 按官方字段分别处理开关、力度和历史。仅对已发出且被明确拒绝的可选字段降级。没有照搬通用模板参数、会话亲和请求头、路由偏好或整个模型目录。 |

### 自动识别与手动指定

自动识别只匹配下列完整主机名，忽略大小写。带有厂商品牌的路径、相似域名或相同模型名都不足以识别厂商。自定义网关需要手动选供应商才能使用相应扩展。手动选择通用兼容端点可关闭厂商推断。

| 设置项 | 自动识别主机 | 只填写官方根地址时使用的 Chat 路径 |
| --- | --- | --- |
| 通义千问 Qwen | `dashscope.aliyuncs.com`、`dashscope-intl.aliyuncs.com`、`dashscope-us.aliyuncs.com`、`cn-hongkong.dashscope.aliyuncs.com` | `/compatible-mode/v1/chat/completions` |
| 月之暗面 Kimi | `api.moonshot.cn`、`api.moonshot.ai` | `/v1/chat/completions` |
| OpenRouter | `openrouter.ai` | `/api/v1/chat/completions` |
| Groq | `api.groq.com` | `/openai/v1/chat/completions` |
| Mistral AI | `api.mistral.ai` | `/v1/chat/completions` |
| MiniMax | `api.minimax.cn`、`api.minimax.io`、`api.minimaxi.com` | `/v1/chat/completions` |
| xAI Grok | `api.x.ai` | `/v1/chat/completions` |

完整自定义路径与查询参数继续保留。以下专有字段限 Chat Completions。手动切换其他协议时，界面与请求按所选协议处理。除 OpenRouter 的平台统一接口外，这六家厂商未匹配的型号不启用专有扩展。旧版和兼容别名单列，避免把历史接口误列为仍在售的官方型号。

### 已核对的型号与字段

下表以 `off` 表示 Pilot 的关闭选项。使用顶层 `reasoning_effort` 的接口通常将其编码为 `none`，开关型接口按表内字段编码。选自动时不强制指定力度。新版工具历史校验来源，旧版无绑定纯文本保留兼容。

| 厂商与来源 | 型号 | Pilot 请求与边界 |
| --- | --- | --- |
| [Qwen Chat API](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions) | `qwen4-max`、`qwen4-35b-a3b` | 关闭用 `enable_thinking=false`，开启时可选 `low/high/xhigh`，历史配置的 medium 映射为 high。仅 Max 启用下述工具历史与工具参数流。 |
| [Qwen Chat API](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions) | `qwen3.8-max`、`qwen3.8-max-0902`、`qwen3.8-flash`、`qwen3.6-flash`、`qwen3.8-27b`、`qwen3.8-2.4t-a95b` | 开启时可选 `low/medium/xhigh`，high 与 max 映射为 xhigh。前四种在工具场景保留历史并支持工具参数流。未同时设置 `thinking_budget`。 |
| [Qwen 思考与工具字段](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions) | `qwen3.7-max`、`qwen3.7-plus`、`qwen3.7-flash`、`qwen3.6-plus`，以及对应的 `2026-05-20`、`2026-05-26`、`2026-07-15`、`2026-04-02` 快照和 `qwen3.6-flash-2026-04-16` | 使用 `enable_thinking` 开关。上述可保留历史的型号携带可用函数工具且未关闭思考时发送 `preserve_thinking=true`，流式工具请求加 `tool_stream=true`。不推测未列快照。 |
| [Qwen Chat API](https://help.aliyun.com/zh/model-studio/qwen-api-via-openai-chat-completions) | `qwen3.5-plus`、`qwen3.5-flash`，以及 Qwen3.5 的 `397b-a17b`、`122b-a10b`、`27b`、`35b-a3b` 和 Qwen3 的 `32b`、`30b-a3b`、`235b-a22b`、`14b`、`8b` | 仅开关思考，前两种支持工具参数流。未为这组开启跨轮思考回放。 |
| [Kimi 思考模型](https://platform.kimi.ai/docs/guide/use-thinking-models) | `kimi-k3`、`kimi-k3.1-pro` | 常开，接受 `low/high/max`，不额外发送 `thinking`。携带工具或普通多轮对话时都保留同源思考。 |
| [Kimi 兼容模式](https://www.kimi.com/help/kimi-api/api-overview)和[官方客户端](https://github.com/MoonshotAI/kimi-cli/blob/main/packages/kosong/src/kosong/chat_provider/kimi.py) | `kimi-k2.6`、`kimi-k2.5` | 旧型号兼容逻辑使用 `thinking.type=enabled/disabled`。未关闭且有工具时回放同源历史。未确认旧型号当前可用性。 |
| [OpenRouter 推理参数](https://openrouter.ai/docs/guides/best-practices/reasoning-tokens) | OpenRouter 路由的 Chat 模型 | 用户指定力度时发送嵌套 `reasoning.effort`，选项为 `none/minimal/low/medium/high/xhigh/max`。平台将最高两档按等量预算解释。具体上游能否接受需按路由确认，未模拟加密的 `reasoning_details`。 |
| [Groq 推理档位](https://console.groq.com/docs/reasoning)与[Qwen 3 32B](https://console.groq.com/docs/model/qwen/qwen3-32b) | `openai/gpt-oss-20b`、`openai/gpt-oss-120b`、`qwen/qwen3.8-27b`、`qwen/qwen3-32b`、`meta-models/muse-spark-open` | GPT-OSS 用 `low/medium/high`。Qwen 3.8 在这三档外支持关闭，Qwen 3 32B 用 `none/default`。Muse 常开，支持 `low/medium/high/xhigh`。不套用 Qwen 官方直连参数。 |
| [Mistral 推理与消息片段](https://docs.mistral.ai/inference/conversations/reasoning) | `mistral-small-2603`、`mistral-medium-3-5`、`mistral-large-4`、`mistral-large-4-0`、`zai-glm-5-3`、`zai-glm-5-3-flash` | Small 和 Medium 只发 `none/high`，none 表示最低推理且不返回思考片段。Large 使用 `low/medium/high`，两款 GLM 使用 `low/high/max`。另识别兼容拼法 `mistral-medium-3.5`，原样发送名称。 |
| [MiniMax OpenAI 兼容接口](https://platform.minimax.io/docs/api-reference/text-openai-api) | `MiniMax-M3`、`MiniMax-M3.1-Flash`、`MiniMax-M4` | M3 的开关用 `thinking.type=adaptive/disabled`。其余两款常开，接受 `low/medium/high/xhigh/max`。思考未关闭时用 `reasoning_split=true` 分离正文和思考，有工具时回放同源历史。 |
| [MiniMax 旧版项目问题记录](https://github.com/MiniMax-AI/MiniMax-M2/issues/121) | `MiniMax-M2`、`MiniMax-M2.1`、`MiniMax-M2.5`、`MiniMax-M2.7` | 保留旧版分离思考输出兼容逻辑，无指定力度选项。该记录仅能佐证旧接口行为，未确认每个历史版本仍可访问。 |
| [xAI 推理参数](https://docs.grok.com/developers/model-capabilities/text/reasoning) | `grok-4.3`、`grok-4.5`、`grok-4.6`、`grok-4.7` | 4.3 支持 `none/low/medium`。4.5 支持 `low/medium/high`。4.6 和 4.7 另支持 `xhigh`。没有将 4.3 的关闭选项推广到其余型号。 |

### 回归证据和局限

三次结果均来自 `pilot-core/src/test/java/com/pilot/core/model/ModelAdapterTest.java` 的独立 JUnit 运行。各行是递增的测试集，不应相加。

| 需要核实的行为 | 首测 | 修复后 | 可复查的测试或日志 |
| --- | --- | --- | --- |
| 官方主机名、网关、型号与力度 | 41 项中 34 项失败 | 41/41 通过 | `detectsOnlyExactOfficialHosts`、`routesSpecialBasesWithoutRewritingCustomGateways`、`displayedEffortMatchesEachWireLevel`，日志为 `target/model-d/adapter/red.log` 和 `green.log` |
| Qwen 3.6 Flash 工具历史和拒绝降级 | 42 项中 1 项失败，缺少 `preserve_thinking` | 42/42 通过 | `qwenFlashToolRequestReplaysOnlyTheMatchingSourceAndDowngradesOnlyTheRejectedField`，日志为 `client-red.log` 和 `client-green.log` |
| 切换协议、手动中转和界面档位 | 56 项中 11 项失败 | 56/56 通过 | `manualProtocolsDoNotAdvertiseUnsupportedChatSettings`、`messagesOnlyOffersTheEffortsAcceptedByItsAdaptiveConfig`、`explicitProviderOnRelayKeepsTheCustomChatPath`，日志为 `protocol-red.log` 和 `protocol-green.log` |

- 测试覆盖了**站点识别**，拒绝将 `官方域名.example.org` 或带厂商字样的路径识别为官方端点。真实本机 HTTP 回环测试覆盖手动指定厂商后保留网关的路径与查询参数。该回环使用三种既有供应商配置，新增七家的字段主要通过请求体测试覆盖。
- Qwen 客户端测试覆盖了**历史与拒绝隔离**，确认同一来源跨用户轮次保留思考原文，更换凭证不回放。该请求拒绝 `preserve_thinking` 后，重试仍保留力度和工具流字段，新客户端仍可用该参数。`nestedOpenRouterRejectionIsLocalAndDoesNotChangeOtherRequests` 覆盖嵌套字段拒绝与新状态隔离。跨端点的同名模型另有共享客户端回归 `GlmParametersTest.chatReplaysUnmodifiedReasoningAcrossUserTurnsOnlyForTheSameEndpoint`，未为每一家逐站重放。
- 以上 56 项的**验证范围**包括适配器、请求体与本机回环验证。没有使用七家供应商的真实账号发起请求，也未做 Windows、Linux 实机验证。不能据此推断全部型号可用、调用会命中缓存或响应更快。
