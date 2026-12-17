# 工程成熟度与完善状态

[English](../improvement-status.md) | [简体中文](improvement-status.md)

> 最后更新：2026-12-17

本工程状态总账记录截至 **2026 年 12 月** Pilot 在 **执行内核与上下文效率 → 验证与持久性 → 安全与沙箱 → 多模型适配 → 设计系统与工作台体验 → 扩展能力** 六条主线上的成熟度，并将每项已落地能力与具体的自动化测试或实测报告一一对应。

---

## 1. 已完成且经验证的能力（2026 年 12 月）

### A. 执行内核、Prompt Cache 与多模型适配

| 能力领域 | 当前状态 | 验证证据 |
| --- | --- | --- |
| **首轮静态开销与 KV-Cache 纪律** | 延迟工具裁剪、冻结初始计划快照与严格只追加前缀历史将首轮静态开销压降 **-51.8%**（`17,446 → 8,412`），热任务跨会话首轮 KV 命中从 **0.0% 升至 94.14%**，未命中输入降低 **-78.1%**，非首轮前缀断裂归零（**33.3% → 0.0%**）。 | [V0](../../evaluation/V0_BASELINE_FLASH_2026-12-07.md) · [V1](../../evaluation/V1_COMPARE_FLASH_2026-12-08.md) · [V2](../../evaluation/V2_FINAL_FLASH_2026-12-08.md) |
| **自动本地抽取式压缩** | 针对 DeepSeek Flash/V4 自动启用免密钥本地抽取式压缩（其他模型可按需手动开启），绕开独立摘要模型仅 `3.81%` 命中的缓存断崖；配对 A/B 中未命中输入再降 **-13.7%**（预算内全过 **10/12 → 11/12**）。 | [LOCAL_CONTEXT_2026-12-12.md](../../evaluation/LOCAL_CONTEXT_2026-12-12.md) · [TRIALS.json](../../evaluation/LOCAL_CONTEXT_TRIALS_2026-12-12.json) |
| **统一 12 提供商 `ModelAdapter` 与协议重放** | 统一适配 OpenAI/Codex、Anthropic、Gemini、DeepSeek、智谱/Z.ai GLM（含 Coding Plan）以及 Qwen、Kimi、OpenRouter、Groq、Mistral、MiniMax、xAI Grok，并内置按端点隔离的 400/422 可选字段拒绝缓存（128 条 / 30 分钟 TTL）。 | `ModelAdapterTest`（**56/56 PASS**）、[`verify-model-continuity.mjs`](../../scripts/verify-model-continuity.mjs)（推理缺失 **58 → 0**、参数失配 **73 → 0**）、[MODEL_ADAPTATION](../../evaluation/MODEL_ADAPTATION_2026-12-12.md) |
| **快速定位、内联诊断与安全文件重写** | `PreFlightLocator`（`0–7 ms`，**19/19** 命中，含中文界面文案 → i18n 键定位）、`InlineCodeDiagnostics`（`6–32 ms`，0 错误）、LSP 3.17 单 `LspPool`、专用 `write_file` 工具以及唯一 `old_string` 编辑（不再强制冗余重读整文件）。 | `PreFlightLocatorTest`、`CodeIndexScaleTest`、[代码索引与定位评测](index-evaluation.md) |
| **Codex 级编码引擎、工具溢出落盘与跨文件原子编辑** | 为 GPT-5.6/GPT-6 与 OpenAI 兼容中转补齐稳定 `prompt_cache_key`、全工具 `ToolOutputSpillover` 首尾定型与流式上游瞬态错误自动重连；升级 `edit_file(files=[...])` 支持 SHA-256 `EditTransaction` 跨文件原子批量提交、`start_line` 消歧与六语言进程内 `FastSyntaxDiagnostics`；接入确定性多模块 `RepoMap`（`<700` tokens）与 `<30 ms` 结构化符号/路由导航（LSP 就绪优先）；放行回环 `curl` 与过滤管道并新增 `BuildTestFailureDigest`。 | [CODEX_PARITY_BENCHMARK](../../evaluation/CODEX_PARITY_BENCHMARK_2026-12-17.md)（`gpt-6-sol` **5/5 全过、33/33 原子检查项**）、`PromptPrefixByteStabilityTest`、`EditFileAtomicBatchAndLineHintTest`、`MultiModuleRepoMapAndSymbolNavTest`、`BuildTestFailureDigestTest` |
| **助手消息块协议 v3（`protocol=3`）** | 类型化 `assistant.block` / `assistant.block.preview` 流式分块、块级搜索与书签（向后兼容 v2），配合标准 `event:heartbeat` SSE 心跳帧消除 45 秒误判断连超时。 | `pilot-server` 与 `pilot-web` SSE / reducer 测试集 |

### B. 验证纪律、持久性与性能加固

| 能力领域 | 当前状态 | 验证证据 |
| --- | --- | --- |
| **跨模块集成构建门禁** | 在 `59ccac02` 更新完整零失败基线，涵盖全仓 Java Reactor、正则安全架构守卫、增量质量门禁与 Schema/SDK 漂移校验。 | Maven Java Reactor（**4,153 项测试全部通过验证**：`pilot-kit` 23、`pilot-core` 2,268、`pilot-server` 1,862）、`RegexSafetyArchitectureTest`、`PackageDependencyTest`、`scripts/quality-gate.mjs`（新增违例 0 处）、`scripts/dev-verify.mjs`、`scripts/gen-schema.mjs --check` |
| **本地 Agent 104 项可靠性审计** | 13 组回归项（A–M）按证据等级透明追踪（**19 直接验证 / 75 部分覆盖 / 10 待取证**），闭环宿主机侧浏览器保存归因、重启租约竞态以及 25 MiB 日志写入热点（**>45.22s → 4.44s–5.65s**）。 | [LOCAL_AGENT_QUALITY](../../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md) · [CHECKLIST](../../evaluation/LOCAL_AGENT_CHECKLIST_2026-12-12.md) · [可靠性](reliability.md) |
| **持久化、重启连续性与强杀安全** | 跨重启无跳号单调 SQLite WAL 序号、先完成中断恢复再接新请求、真实进程级 `SIGKILL` 命令持有者与合并中途强杀（绝不向陈旧 PID 发信号），以及只读长稳基线（**29,481 请求 / 0 错误**，`p99 = 5 ms`）。 | `ServerDurabilitySoakTest`、`InterruptedRunRecoveryTest`、`TaskControlRecoveryTest`、`SubagentRecoveryTest`、`GitWorktreesRecoveryTest`、`CommandTaskManagerHardKillTest`、`GitWorktreesMergeCrashTest`、`recovery-smoke.mjs`（**8/8**） |
| **收尾纪律与多生态验证隔离** | 消除绿灯后冗余复检（**6/9 → 0/11**），落地缺失 linter 软放行（`COMPLETED` + 脱敏 `> [!NOTE]`），隔离非 Maven 命令与陈旧 Surefire XML，并强制宿主机侧浏览器证据归因。 | **116/116** Harness 单测、[V2 最终报告](../../evaluation/V2_FINAL_FLASH_2026-12-08.md)、[与验证类工具的差异](verification-approach.md) |
| **工作区代码索引** | 300 文件合成规模测试 + 过滤 `.pilot-eval` 与 `.pilot-maintenance` 后的 **2,839 文件**真实仓库基线（热查询 `36–55 µs`；`AgentLoop` 重复定义 **22 → 6**）。 | `CodeIndexScaleTest`、`CodeIndexAndGraphTest`、[代码索引与定位评测](index-evaluation.md) |

### C. 安全、沙箱、浏览器与工作台体验

| 能力领域 | 当前状态 | 验证证据 |
| --- | --- | --- |
| **三层三档 fail-closed 命令沙箱** | `SESSION > PROJECT > GLOBAL` 三层覆盖 `READ_ONLY`、`WORKSPACE_WRITE`、`FULL_ACCESS`；macOS Seatbelt 与 Linux bubblewrap 支持 PTY 透传；Windows 受限令牌运行器 fail-closed（退出码 `127`，如实报告 `partial`），固定共享缓存 SID 提速（**约 37s → 约 0.5s**）并保留绝对 `--workdir`。 | `OsSandboxTest`、`PermissionSettingsTest`、`EffectivePermissionResolverTest`、`RunCommandToolTest`、[Windows 命令沙箱](windows-sandbox.md) |
| **Wave 4 设计系统与视觉 QA（`APPROVE`）** | 纯中性深色界面（`\|B - R\| <= 4`）、60fps 流式渲染（`P99 16.8 ms`）、0 DOM 重叠、0 WCAG 2.1 AA 对比度失败、主 CSS gzip **-9.7%**、统一 `SelectField` / `CopyButton` / 加载态按钮 / 悬停暂停通知、生成式 UI HTML/SVG 沙箱卡片、内联 Plan 审阅批注与自定义工作区壁纸。 | [`visual-director-audit.mjs`](../../pilot-web/frontend/scripts/visual-director-audit.mjs)（36 场景，**9.3/10**）、**44/44** 护栏单测、[WAVE4_VISUAL_QA_REPORT](../../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md) |
| **侧边栏状态、输入框徽章与 Doro 工作台** | Antigravity/Codex 风格单行旋转圆环 + 常驻右对齐时间戳、紧凑审批/选择胶囊、输入框内联技能/模式徽章、用户消息时间戳与点击外部收起，以及 **Doro 可执行任务工作台**。 | `pilot-web` 单元测试与 UI 冒烟套件 |
| **Ego Lite（`/ego-browser`）与 25 内置 + 外部技能** | 内置 `ego-browser` 技能 + 单轮 `/ego-browser` 定向路由（`BrowserRuntime.forEgoSession()`、`releaseTurnControl()`、自动 `act` 模式）、25 项内置技能、`~/.agents\|~/.agent\|~/.claude\|~/.cursor/skills` 外部发现与 `/<name>` 回落。 | `EgoBrowserBackendTest`、`BrowserModeTest`、`SkillCatalogTest`、`SkillServiceTest` |
| **子代理安全上限与脱敏诊断** | 运行时硬上限（深度 **3**、单次步数 **18**、单轮派生 **6**、并发 **4**）、无头 CLI（`exec / -p`）、ACP 执行桥接，以及实时 **设置 → 诊断** + `SecretScrubber` 递归脱敏导出（`sanitized=true`）。 | `SubagentDualModeAndDepthTest`、`DiagnosticsExportControllerTest` |

---

## 2. 有意后置与待补齐验证项

- **Windows / Linux 物理像素 QA 与多 OS 物理沙箱实测**：Wave 4 视觉 QA 的物理 Chromium/Electron 截图在 macOS arm64 完成（Windows/Linux 安全区 CSS 与脚本已静态验证）；macOS Seatbelt 与 Linux bubblewrap 参数矩阵由单元测试与各平台 CI 分别验证，不以单机结果替代三平台实机验证。
- **7 家新适配 Chat 提供商的商业账号实测**：Qwen、Kimi、OpenRouter、Groq、Mistral、MiniMax 与 xAI Grok 已通过 `ModelAdapterTest`（56/56）与回环协议重放验证；真实商业账号长稳测试不在仓库 CI 范围内。
- **签名原生安装器、自动更新与崩溃日志合并回滚**：自包含 `jlink` 桌面包已就绪（`scripts/package-desktop-release.mjs`）；OS 签名安装器、自动更新以及 worktree 合并中途崩溃日志自动回滚排期至后续分发与显式日志设计阶段。
- **磁盘持久化符号索引 / `mtime` 快路径**：2,839 文件全树增量哈希目前约 `2.2s`；待超大 monorepo 需要亚秒级刷新时再推进持久化索引。

---

## 3. 本机复跑验证

如需一键执行跨模块统一验证，可直接调用统一入口：

```sh
node scripts/dev-verify.mjs --quick   # 快速校验文档 + 前端 + 单元测试
node scripts/dev-verify.mjs --all     # 全量跨模块验证
```

定向运行持久性、沙箱、协议连续性与本机压测：

**macOS / Linux：**

```sh
./mvnw -o -pl pilot-core -am -Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest,ModelAdapterTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

./mvnw -o -pl pilot-server -am \
  -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

node scripts/verify-model-continuity.mjs
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

**Windows（PowerShell）：**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest,ModelAdapterTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

.\mvnw.cmd -o -pl pilot-server -am `
  "-Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

node scripts/verify-model-continuity.mjs
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

---

## 相关文档

- [基准评测与工程验证](benchmarks.md) — 2026 年 12 月 Flash V0→V2、Wave 4 视觉 QA、本地上下文、多模型适配与 Multi-SWE-bench 报告
- [演进路线图与成熟度矩阵](roadmap.md) — 子系统成熟度总览与近期工程重点
- [可靠性：持久化、重启与长稳](reliability.md) — 104 项可靠性审计、`SIGKILL` 边界与长稳基线
- [Windows 命令沙箱](windows-sandbox.md) — Windows 受限令牌沙箱设计与 ACL 修复
- [代码索引与定位评测](index-evaluation.md) — `CodeIndex`、`PreFlightLocator` 与 LSP 3.17 实测
