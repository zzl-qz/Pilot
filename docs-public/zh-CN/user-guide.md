# 功能与工作台指南

[English](../user-guide.md) | [简体中文](user-guide.md)

> 最后更新：2026-12-15

本指南覆盖 Pilot **Wave 4 工作台**在 Web 端与 Electron 桌面端的日常工作流：组织项目与多会话侧边栏、使用 Doro 任务工作台与生成式 UI 卡片、控制执行模式与斜杠命令徽章、处理审批与中途纠正、查看代码 Diff 与 Shadow Git 检查点回退、驱动浏览器自动化（含 Ego Lite），以及管理 12 家提供商模型、定时任务与数据备份。

首次安装与启动请见[首次启动指南](getting-started.md)；完整环境变量与 YAML 属性请见[配置参考](configuration.md)。

---

## 1. 项目、侧边栏状态与工作台体验

### 项目与多目录工作区
- 以 **项目（Project）** 组织会话，每个项目可通过系统文件夹选择器或内置服务端目录浏览器绑定**最多 12 个目录**。
- 每个项目都会记录创建时的初始 Git 基线，并支持设置项目级安全/沙箱预设（`inherit`、`READ_ONLY`、`WORKSPACE_WRITE`、`FULL_ACCESS`）。
- 删除会话或项目时，会一并清理其内部文档、导出文件与受管浏览器证据，绝不改动你工作区里的源代码文件。

### Antigravity / Codex 风格侧边栏会话状态与筛选
- 支持通过分段胶囊 **`全部` / `进行中` / `待处理` / `未读`** 筛选会话，也可置顶重点线程或归档已完成任务。
- 侧边栏每一行均采用单行布局，常驻右对齐时间戳（`刚刚`、`2m`、`5m` 等）并搭配清晰的状态指示器：
  - 运行中的会话在时间戳旁展示单行 Codex 风格旋转圆环；
  - 待批准与待选择会话以高对比紧凑胶囊（`待批准` / `待选择`）和跨会话提醒条高亮呈现；
  - 已暂停、已中断、失败与未读会话展示极简语义图标与未读圆点，已完成和已取消会话保持视觉安静。
- 当多个会话同时操作重叠目录时，可通过 **工作区协调看板** 监控目录独占租约（含 TTL 到期释放、非 Git 目录无死锁协调、显式交接与停滞看门狗告警）。
- 随时按 **`Cmd/Ctrl + /`** 打开分组快捷键速查表，或唤起命令面板快速打开工作区、IDE 或终端。

![Pilot 多会话侧边栏状态圆环、筛选胶囊与实时沙箱内联 Diff 审批面板](../images/pilot-inbox-desktop.png)
*桌面侧边栏展示 Antigravity/Codex 单行状态圆环、筛选胶囊（`全部 / 进行中 / 待处理 / 未读`）、待批准/待选择胶囊，以及右侧沙箱内 `RateLimitFilter.java` 实时内联 Diff 审批面板。*

### Wave 4 设计系统、生成式 UI 与对话交互
- **纯中性深色与日间浅色主题**：视觉终审评分 `9.3/10`，零 WCAG 2.1 AA 对比度失败、零 DOM 重叠，**60fps 流畅流式输出（`P99 16.8 ms`）**（见[Wave 4 视觉 QA 报告](../../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md)）。工作区支持 **4 套内置壁纸**或自定义背景图。
- **统一交互基础组件**：全界面统一 `SelectField` 下拉框、覆盖对话块/笔记/检查器与输入栏的 `CopyButton`、设置页/项目编辑器/方案评审中的加载态按钮，以及鼠标悬停或键盘聚焦时自动暂停倒计时的语义通知横幅。
- **助手消息块协议 v3（`protocol=3`）**：回复按类型化块流式呈现，支持块级搜索与书签、**用户消息发送时间戳**与长提示词点击外部自动收起、**内联逐条 Plan 审阅批注**，以及隔离的 **生成式 UI HTML/SVG 沙箱卡片**（最高 256 KB），用于承载可交互图表与原型预览。

![Pilot 浅色桌面工作台：展示实时流式回复、Markdown 表格、带 CopyButton 的代码块与状态栏](../images/pilot-workbench-light-desktop.png)
*日间浅色主题 Wave 4 工作台：实时流式输出、结构化 Markdown 指标表格、带 `CopyButton` 的 TypeScript 语法高亮代码块、已改动文件条以及底部沙箱/模型/预算状态栏。*

### 想法草稿与 Doro 可执行任务工作台
- **想法（Scratchpad）**：在任务运行期间可随时在输入框旁记录会话级草稿，不会被自动发送；准备好时点击即可插入输入框继续编辑。
- **Doro 可执行任务工作台（`PetDoroWorkbench`）**：可选的桌面/Web 伴侣宠物兼任轻量可执行迷你工作台——内置气泡提示、设置页尺寸与位置偏好、上下文感知快捷动作（响应改动文件、计划进度与运行结果）、斜杠命令与技能自动补全、未读任务收件箱计数、即将触发的定时任务状态以及一键草稿记录，全程不打断当前主对话线程。

---

## 2. 执行控制：模式、斜杠徽章与任务队列

### `plan` / `act` 模式切换（`Shift+Tab`）与 Smart-Direct 默认策略
在输入框按 **`Shift+Tab`** 可即时切换：
- **`plan`（只读分析）**：在后端工具装配层直接剥离全部写入与副作用工具（含延迟工具），并强制应用 `READ_ONLY` 权限检查，支持执行前对计划条目逐条添加内联批注。
- **`act`（执行模式）**：允许文件编辑、命令执行与浏览器交互，并受当前权限档位与命令沙箱约束。

Pilot 默认采用 **Smart-Direct 工作流**（`pilot.workflow.plan-approval-before-edit=false`），常规 `act` 请求直接执行而不强制改前停顿审批方案；需要改前审批时可在设置页开启，或以 `/plan` 启动本轮。`plan`/`act` 选择按**单条消息**绑定，排队消息与续跑任务均保持各自模式。`/ego-browser` 等交互式浏览器命令会自动将该轮切换为 `act` 模式。

### 斜杠命令与输入框内联徽章
在输入框输入 `/` 可快速选择内置模式、快捷指令或已启用技能；选中的模式与技能会直接以可移除的**内联徽章**呈现在输入框内，并与附件徽章并列显示。

![Pilot 输入框斜杠命令与技能选择器：高亮 /ego-browser 与已附带文件徽章](../images/pilot-skills-composer-desktop.png)
*输入框 `/` 弹层高亮显示已安装技能中的 `/ego-browser`，同列展示 `/design-review`、`/spring-audit`、`/release-check`、`/boost`、渐进式 `/swarm` 与 `/pipeline` 提示，以及已附带的草稿文件徽章（`checkout-qa-plan.md`）。*

| 斜杠命令 | 类型 | 行为说明 |
| --- | --- | --- |
| `/plan [目标]` | 模式 | 只读调研代码并起草可执行方案，支持逐条内联批注 |
| `/goal [目标]` | 模式 | 多步自主执行，并经过独立的收尾验证门禁 |
| `/review [范围]` | 模式 | 固定独立代码审查协议，仅暴露只读工具 |
| `/browser [URL 或任务]` | 模式 | 将网页巡检或交互任务委派给隔离的 `browser_agent` 子代理 |
| `/ego-browser [URL 或任务]` | 模式 | 仅将本轮 `browser_agent` 定向路由至本机 **Ego Lite**，不改动全局浏览器引擎设置 |
| `/teamwork [任务]` | 模式 | 将复杂任务拆分给并行子代理，在隔离 Git worktree 中修改后串行三方合并与审阅 |
| `/swarm [目标]` | 模式（高级） | 基于共享留言板（`SwarmBoard`）的多代理协作，子代理自行认领任务并通过 `@mention` 通信 |
| `/pipeline [名称 参数]` | 模式（高级） | 执行可复用的多代理审查或「测试→修复」YAML 流水线 |
| `/grill-me [方案]` | 模式 | 严格只读的交互式设计访谈，每次聚焦提出一个关键问题 |
| `/boost [问题]` | 模式 | 多假设深度推理，配合对抗性核查与假设账本 |
| `/btw <问题>` | 模式 | 旁路只读提问，不打断也不改写当前主运行状态 |
| `/effort <档位> [任务]` | 模式 | 设置单轮推理强度（`auto`、`off`、`minimal`、`low`、`medium`、`high`、`xhigh`、`max`） |
| `/compact [关注点]` | 模式 | 立即执行上下文压缩以释放模型上下文窗口 |
| `/schedule [规则]` | 模式 | 打开定时任务管理面板，或起草一次性/周期性计划 |
| `/test`、`/fix`、`/run`、`/explain` | 快捷指令 | 展开为结构化的测试、故障修复、运行验证或代码讲解提示词 |
| `/<skill-name>` | 技能 | 激活任意内置（25 项）、项目、用户或外部兼容目录技能（未声明 `command` 的技能自动回落至 `/<name>`） |

完整的规则与技能机制见[技能、规则与斜杠命令](skills-and-rules.md)。

### 消息排队、中途纠正与附件
- **后续队列**：任务运行期间提交的新消息会进入排队列表，每条队列项独立保存自身的 `plan`/`act` 模式、附带技能、文件附件与验收条件。支持暂停/恢复队列、调整顺序、编辑草稿或在派发前撤回。
- **中途纠正（立即纠正当前）**：无需清空后续队列即可即时调整当前运行方向。
- **附件支持**：支持拖放或粘贴文件到输入框（默认单文件 **32 MiB**、单条消息合计 **64 MiB**，可通过 `pilot.attachments.*` 配置）。仅 PNG、JPEG、WebP 与 GIF 会作为视觉图片送入模型，其余文档与压缩包按文本或结构化预览安全解析。

### 审批与故障韧性
- **内联 Diff 审批**：文件改动审批卡直接展示语法高亮内联 Diff、当前沙箱状态徽章（`沙箱内`）、附带拒绝原因、批量批准低风险项、按工作区目录前缀设置允许规则以及键盘快捷键（`Alt+1..9`、`Alt+Y`、`Alt+N`）。
- **桌面置顶悬浮提醒**：当 Electron 桌面窗口失焦或最小化时，Pilot 会弹出置顶审批/选择浮窗（可直接点击批准/拒绝），并触发系统任务栏/Dock 提醒。
- **瞬态故障韧性**：内置 HTTP 429/5xx 分级退避重试（识别 `Retry-After`）、休眠唤醒退避预算补偿、标准 `event:heartbeat` SSE 心跳帧（消除 45 秒误判断连），以及带游标重放的有界 SSE 自动重连。

### 上下文压缩、项目规则与长期记忆
- **保缓存上下文预算与自动本地抽取式压缩**：在 80% 占用率以下保持历史严格只追加（实测纯追加主轮次 KV 命中率 **98.06%**）。触发压缩时，针对 DeepSeek Flash/V4 自动执行**免密钥本地抽取式压缩**（其他模型亦可按需开启），免去额外摘要模型调用——在配对试验中将未命中输入再降 **-13.7%**，同时在压缩阶段保护已加载的 `use_skill` 指令内容。
- **项目规则与记忆**：项目规则自动加载 `AGENTS.md`（支持 `@import` 与 monorepo 子目录）及 `.pilot/rules`。长期记忆通过独立的 `MEMORY.md` 预算管理：`remember` 工具仅写入待审草稿，`read_memory` 提供免密钥本地加权检索。

---

## 3. 代码智能、快速编辑、检查点与成果交付

### 内置代码智能、定位与 Git 工具
- **`PreFlightLocator` 与 `code_symbol`**：0-Token 前置目标定位与中文 UI 文案 → i18n 键反查（耗时 `0–7 ms`），搭配 `CodeIndex` / `CodeGraph` 符号大纲、跨文件定义检索（2,839 文件热查询 `36–55 µs`）与仓库鸟瞰 `RepoMap`（`code_symbol mode=map`）。详见[代码索引与定位评测](index-evaluation.md)。
- **`InlineCodeDiagnostics`、`code_diagnostics` 与 LSP 3.17**：写后即时内联诊断（`6–32 ms`）、面向 Maven / Gradle / TypeScript（本地 `tsc`）/ Go（`go vet`）/ Python（`pyright`/`ruff`）/ Rust（`cargo check`）的项目级诊断，以及通过共享 `LspPool` 托管的可选 **LSP 3.17** Pull 诊断。
- **只读 Git 与隔离 Worktree**：并行只读 `git_status`、`git_diff`、`git_log` 工具；`/teamwork` 与 `/swarm` 多代理并行改代码时使用隔离 Git worktree，完成后经显式三方合并交回原目录。

### 容错快速编辑与 Shadow Git 时间旅行检查点
- **`edit_file` 与 `write_file`**：`edit_file` 采用唯一 `old_string` 匹配（命中唯一片段时不再强制冗余重读整文件；`ReadTracker` 会合并多片段未读区间并附宽窗口提示），专用的 `write_file` 负责整文件重写，配合 `delete_file` 与 `move_file` 形成完整文件操作集。
- **检查点（Checkpoints）**：由 **Shadow Git 崩溃安全写前快照**支撑，支持按**只撤代码**、**只撤对话**或**一起撤**三种范围回退。恢复代码前 Pilot 会校验快照指纹链，若检测到工作区外手工修改冲突，会直接阻止静默覆盖。

### 变更面板、成果交付与通用预览
- **变更面板**：查看支持自动换行虚拟化的语法高亮统一 Diff、勾选暂存文件、免密钥生成确定性提交说明，并通过 UTF-8 安全的 `git commit --only -F -` 直接提交。
- **零外部依赖通用预览**：支持代码语法高亮（CodeMirror 6）、PDF（`pdfjs-dist`）、图片与音视频、结构化 DOCX/XLSX/PPTX（含电子表格公式计算结果）以及 `.zip`/`.jar`/`.war`/`.epub` 目录清单。
- **成果与 Office 交付物**：内置 `office` 工具可生成并核验结构化 XLSX、PPTX、DOCX 与 PDF 交付物，并与 Markdown 报告一同展示在右侧 **成果** 检查器中，强绑定 `ValidationLedger` 验证结论。

![Pilot 深色桌面工作台：含已验证成果检查器与绿色验证状态条](../images/pilot-work-product-desktop.png)
*已完成会话视图：展示已改动文件汇总（`+26 -2`）、通过的检查记录、绿色「已验证」状态条，以及右侧「成果」检查器中带预览、审阅与下载操作的已验证 Markdown 验收报告。*

---

## 4. 浏览器自动化、联网搜索与 MCP

### 浏览器引擎与隔离子代理
Pilot 在 **设置 → 浏览器**（`PUT /api/settings/browser`）中支持三类浏览器引擎：
1. **`builtin`（默认）**：受管 Playwright Chromium（三锚点 v2 元素定位、ARIA 树敏感字段脱敏、多标签弹窗回收、`storageState`、网络 Mock），画面实时镜像在右侧 **浏览器** 面板中，支持 Take Control 毫秒级抢占、人工 `handoff` 以及带框选坐标标注的 `.replay.json` 过程录像。
2. **`cdp`**：接入本机回环 Chrome / Edge 远程调试端口（`PILOT_BROWSER_CDP`），且严格限制仅访问已配置的 `allow-hosts`。
3. **`ego`（Ego Lite）**：桥接本机 `ego-browser`，复用你已登录的浏览器会话，同时继续强制执行主机放行/拒绝策略、敏感页人工交接与破坏性 CDP 黑名单。即使全局引擎仍为 `builtin`，在输入框输入 `/ego-browser` 也可仅把本轮定向路由至 Ego Lite，并在轮次结束时自动释放控制权（`releaseTurnControl()`）。

页面内脚本执行（`evaluate`）始终需先经审批；若通过站点级授权按钮批准，会在 `~/.pilot/workspace-allow.json` 中写入细粒度的动作级规则（`browser(evaluate:https://host)`），且绝不会连带放开上传、下载或敏感页交互。完整架构与截图见[浏览器自动化与 Ego Lite](browser-automation.md)。

### 免密钥优先的联网搜索与网页抓取
- **`web_search`** 无需任何付费 API Key 即可通过懒启动的本机 **SearXNG** 开箱使用，并在主源失败时自动回退至免密钥公开只读 API（Wikipedia、GitHub、StackOverflow、Hacker News、arXiv、OpenAlex）。也可按需在 **设置 → 搜索** 或环境变量中配置 **博查 Bocha**、**Tavily**、**Brave**、**Serper** 或 **Exa** 密钥。
- **`web_fetch`** 自动识别 UTF-8 / GBK / GB18030 编码、提取 `<article>`/`<main>` 正文、限制 `2 MiB` 体积上限，并在每次重定向跳（最多 5 跳）前重新校验 SSRF 安全边界。

### MCP 服务器
- 同时支持本机 **`stdio`** 与远程 **Streamable HTTP / SSE** 传输（支持 `Mcp-Session-Id`、JSON/SSE 响应及传统 SSE 405 自动回退）。
- 设置页提供常用免 Key 模板一键填入（Filesystem、Fetch、Git、Memory、Sequential Thinking、Context7），并由加密配置哈希与工具定义钉住机制保障安全（详见[MCP 信任模型](design-mcp-trust.md)）。

---

## 5. 多提供商模型、自动故障转移与语音输入

- **12 提供商 `ModelAdapter` 与预设管理**：可保存多套云端与本机预设，覆盖 **OpenAI / Codex**、**Anthropic Claude**、**Google Gemini**、**DeepSeek**、**智谱 / Z.ai GLM（含 Coding Plan）**、**Qwen**、**Kimi**、**OpenRouter**、**Groq**、**Mistral AI**、**MiniMax**、**xAI Grok** 以及免密钥本机推理服务（Ollama、LM Studio、llama.cpp、vLLM）。可在 **设置 → 模型** 或输入框 `ModelPicker` 中随时切换预设与单轮推理强度。
- **备用预设自动故障转移**：可将任意预设标记为备用（例如「云端接口 → 本机 Ollama 兜底」）。主模型在 HTTP 429/401/402/403 耗尽重试或网络断连时会自动切至备用预设继续完成当前运行，不修改全局默认配置，且不会对 400 参数错误、上下文超限或用户主动取消盲目转移。
- **语音输入**：支持 `自动`、浏览器免密钥 Web Speech API，或兼容 OpenAI 协议 / 本机 `whisper.cpp` / `faster-whisper` 转写端点（`PILOT_VOICE_MODEL`、`PILOT_VOICE_MAX_RECORDING_SECONDS`）。

---

## 6. 定时任务、通知与备份诊断

- **定时任务工作台**：在 Pilot 服务端在线期间按每条计划保存的时区运行一次性或周期性任务，具备确定性夏令时处理（回拨重复时刻只执行一次，前跳不存在时刻自动跳过）。每条任务清晰追踪生命周期状态（`待执行`、`等待唤醒`、`已完成`、`需要处理`），独立绑定模型预设与推理强度，在隔离 Git worktree 中运行并记录基线提交，同时提供一键改期与执行历史视图。
- **结果通知**：支持桌面通知以及携带 `Idempotency-Key` 的 Webhook 投递，投递失败最多自动重试 6 次而不重新执行原任务。
- **备份与脱敏诊断**：可在 **设置 → 诊断** 中一键执行校验备份或导出脱敏诊断包（`sanitized=true`）。离线恢复与回滚命令见[部署与运维指南](deployment-and-operations.md#6-备份离线恢复与回滚)。

![Pilot 定时任务与自动化工作台弹窗：展示 4 种任务状态、模型与推理配置、隔离 worktree 路径与执行历史](../images/pilot-schedules-automation-desktop.png)
*定时任务与自动化工作台弹窗：涵盖多种生命周期状态的任务列表、逐任务模型与推理强度下拉选择、隔离 worktree 路径与基线提交、改期控件以及执行历史记录。*

---

## 相关文档

- [配置参考](configuration.md) — 完整环境变量、YAML Profile 与 `.pilot/` 目录结构
- [技能、规则与斜杠命令](skills-and-rules.md) — 自定义技能、外部技能发现与 `AGENTS.md`
- [浏览器自动化与 Ego Lite](browser-automation.md) — 三类浏览器引擎、`/ego-browser`、录像回放与隐私护栏
- [完成凭证、策略与任务交接](completion-capsule.md) — 审计交付物与安全移交任务
- [故障排查与 FAQ](troubleshooting.md) — 常见运行故障与排错清单
