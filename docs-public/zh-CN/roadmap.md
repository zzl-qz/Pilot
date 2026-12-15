# 演进路线图与成熟度矩阵

[English](../roadmap.md) | [简体中文](roadmap.md)

> 最后更新：2026-12-15

本路线图如实反映 Pilot **2026 年 12 月的真实代码库状态**——明确区分哪些能力已完成并经实测验证，哪些项被有意后置，以及哪些路径仍在推进跨平台物理实机验证。

---

## 1. 子系统成熟度矩阵

| 子系统 | 成熟度 | 代码依据与已知边界 |
| --- | --- | --- |
| **核心 Agent 循环、KV-Cache 与压缩（`pilot-core`）** | **成熟** | 事件溯源循环、`PreFlightLocator`（`0–7 ms`，19/19 命中）、`InlineCodeDiagnostics`（`6–32 ms`）、`write_file` + 唯一 `old_string` 编辑、Flash V0→V2 首轮开销 **-51.8%** / 热任务首轮 KV 命中 **94.14%** / 未命中输入 **-78.1%** / 前缀断裂 **0%**、自动本地抽取式压缩（未命中输入 **-13.7%**），以及 Multi-SWE-bench 基线（官方 `pass@1` **+10.0 pp**）。 |
| **多提供商 `ModelAdapter`（12 家提供商）** | **成熟（协议线级已验证）** | 统一适配 OpenAI/Codex、Anthropic、Gemini、DeepSeek、智谱/Z.ai GLM（含 Coding Plan）+ Qwen、Kimi、OpenRouter、Groq、Mistral、MiniMax、xAI Grok；`ModelAdapterTest` **56/56**，连续性验证 **58 → 0** 推理缺失与 **73 → 0** 参数失配。*（新适配的 7 家 Chat 提供商经协议线与回环测试验证，未含商业账号实测。）* |
| **运行时内生验证与完成凭证** | **成熟** | `ValidationLedger`、`WorkspaceFingerprint` `STALE` 追踪、宿主机侧浏览器保存归因、多生态作用域验证、缺失 linter 软放行（`0/11` 绿灯后冗余复检）、`pilot.policy.yaml`、JSON/Markdown 完成凭证以及任务胶囊导出/导入 API。*（导入胶囊 UI 目前仍以 API 为主。）* |
| **持久化、崩溃恢复与备份恢复** | **成熟** | SQLite WAL 事件存储、SSE v3（`protocol=3`、`event:heartbeat`）游标回放、重启租约竞态修复、进程级 `SIGKILL` 测试、104 项可靠性审计（`19` 直接 / `75` 部分 / `10` 待取证）、25 MiB 日志写入修复（`>45.22s → 4.44s–5.65s`）、长稳压测（`29,481` 请求 / `0` 错误）、校验备份与离线 `maintenance restore/rollback`。 |
| **权限、MCP 信任与插件契约** | **成熟** | 四档权限模式（`AUTO` 与 Full Access 对齐并保留不可绕过的 `CommandRiskGuard` 硬红线）、SHA-256 `configHash` + `toolHash` MCP 钉住、15 条已发布能力契约（`Contracts.java`）、进程外 stdio 插件（`ext.plugin_host@1`）、无头 CLI（`exec / -p`）与 ACP 执行桥接。 |
| **技能、项目规则与斜杠模式** | **成熟** | `AGENTS.md` + `@import` + 子目录规则 + `.pilot/rules`、**25 项内置技能**、外部兼容用户目录发现（`~/.agents`、`~/.agent`、`~/.claude`、`~/.cursor/skills`）、三级渐进式披露、输入框徽章与 `/<name>` 回落。 |
| **浏览器自动化与 Ego Lite 桥接** | **活跃 / 已验证** | 隔离 `browser_agent`、Playwright Chromium（三锚点 v2、ARIA 敏感字段脱敏、`storageState`、网络 Mock、多标签弹窗回收）、回环 CDP、Ego Lite（`EgoBrowserBackend`、`/ego-browser`、`releaseTurnControl()`）、Take Control、人工 `handoff`、`.replay.json` 帧标注与支付硬拦截。 |
| **OS 命令沙箱** | **按平台就绪** | 全局 / 项目 / 会话三层 `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS`；macOS Seatbelt 与 Linux bubblewrap 支持 PTY 设备透传（覆盖单元测试矩阵与平台 CI）；Windows fail-closed 受限令牌运行器（`partial` 强度、共享缓存 SID `~37s → ~0.5s`、ACL 修复/回滚）。 |
| **Web 工作台（Wave 4）与 Electron 桌面端** | **活跃 / 已验证** | Wave 4 视觉 QA **`APPROVE`**（36 场景、**0** 重叠、**0** 对比度失败、60fps `P99 16.8 ms`、CSS gzip **-9.7%**、评分 **9.3/10**）；生成式 UI HTML/SVG 沙箱卡片、内联 Plan 批注、Antigravity/Codex 侧边栏状态、输入框徽章、Doro 可执行任务工作台、Electron 45 宿主 + `jlink` 打包器。*（物理 Win/Linux 像素实拍与签名安装器待补齐。）* |
| **Android 伴侣客户端（`0.2.7-preview`）** | **预览** | iroh 1.1.0 加密 QUIC P2P/中继、幂等回执（`pilot/remote/2`）、断网核对、跨网络真机测试已完成。*（暂不支持系统后台推送与 iOS；三拓扑延迟采集持续推进。）* |
| **代码索引与 LSP 3.17（`CodeIndex` / `LspPool`）** | **活跃** | 跳过 `.pilot-eval`/`.pilot-maintenance` 后，2,839 文件热查询达 `36–55 µs`、Java/Python 词法精度修复、LSP 3.17 Pull 诊断与单 `LspPool`。*（标识符级引用匹配；全树增量刷新哈希约 `2.2s`。）* |

---

## 2. 2026 年 12 月已完成里程碑（源自仓库提交历史）

- **Flash V0 → V1 → V2 内核、KV-Cache 与收尾纪律（`de9eb2ff`、`cc30ba56`、`4fd8c427`、`399c47c4`）**：首轮开销 `-51.8%`、热任务跨会话首轮 KV 命中 `0.0% → 94.14%`、未命中输入 `-78.1%`、前缀断裂 `0%`、绿灯后冗余复检 `0/11`、新增 `write_file` + 唯一 `old_string` 快速编辑以及 `PreFlightLocator` + `InlineCodeDiagnostics`。
- **Wave 4 设计系统、生成式 UI 与工作台打磨（`07368aaf`、`02d851d2`、`8ef96803`、`e97f1e9c`、`ffb769dd`）**：视觉 QA 终审 `APPROVE`（`9.3/10`、0 重叠/0 对比度失败、60fps）、助手消息块 v3（`protocol=3`）、生成式 UI HTML/SVG 沙箱卡片（256 KB）、内联逐条 Plan 批注、自定义壁纸、Antigravity/Codex 侧边栏状态、统一 `SelectField`/`CopyButton`/加载态按钮、输入框技能/模式徽章与 **Doro 可执行任务工作台**。
- **12 提供商 `ModelAdapter` 与本地抽取式压缩（`ac73f246`、`cc6113f6`、`eac417c7`）**：新增 7 家 Chat 提供商适配与按端点隔离的 400/422 可选字段拒绝缓存，修复协议回放（推理缺失 `58 → 0`、参数失配 `73 → 0`），落地 DeepSeek Flash/V4 自动本地抽取式压缩，并通过完整集成构建门禁（**3,665** Maven + **917** Web + **343** Node 测试）。
- **Ego Lite 浏览器集成与外部技能发现（`9ee25f20`、`b157b30e`、`bbdd7c39`、`7b6b7ab2`）**：落地 `BrowserBackend.releaseTurnControl()`、`BrowserRuntime.forEgoSession()`、`EgoBrowserBackend` + `ego-bridge-template.mjs`、25 项内置技能（含 `ego-browser`）、外部兼容用户目录发现（`~/.agents`、`~/.agent`、`~/.claude`、`~/.cursor/skills`）与 `/<name>` 回落。
- **无头 CLI、ACP 桥接与系统加固（`e0a3c47a`、`17aef691`、`d4e844a2`、`c44bfc5a`、`c2a7ad44`）**：无头 `exec / -p` CLI、ACP 执行桥接、macOS/Linux 沙箱 PTY 透传、Shadow Git 崩溃安全快照、LSP 3.17 对齐、标准 SSE `event:heartbeat`、104 项可靠性审计与 `scripts/dev-verify.mjs`。

---

## 3. 近期工程重点

立足 [benchmarks.md](benchmarks.md)、[improvement-status.md](improvement-status.md) 以及本地工作区迭代清单 `docs/DEVELOPMENT_PLAN.md` *（已纳入 `.gitignore`，仅本地维护）*：

1. **补齐 Monorepo 回归覆盖与多轮重复基准**：在 12 月 8–12 日 `LintGate` 与多生态验证修复（`de9eb2ff`、`cc30ba56`、`4c8c409c`、`271d8ea1`）基础上，继续扩展自定义 TypeScript monorepo 脚本的自动化回归覆盖，并开展多轮重复（`≥3`）、更大样本量的架构基准评测。
2. **跨平台物理实机验证**：补齐 Wave 4 视觉 QA 在 Windows 与 Linux 上的物理像素验收，通过 `node scripts/verify-desktop-host.mjs` 扩展物理机宿主验收日志，并发布标准化的三拓扑移动端物理延迟基线表（`--measure`）。
3. **补齐任务胶囊 UI 与剩余可靠性核查点**：在已有胶囊导出入口旁补齐一等 UI 导入流程，并推进[本地 104 项可靠性核查清单](../../evaluation/LOCAL_AGENT_CHECKLIST_2026-12-12.md)中剩余 10 项待直接取证条目。
4. **超大 Monorepo 索引优化**：评估磁盘持久化符号索引或 `mtime` 快路径，将大型仓库的增量刷新压至 1 秒以内。

---

## 4. 有意后置项（不在当前范围）

- **签名原生安装器、自动更新与自动版本回滚** — 排期至正式产品分发阶段。
- **worktree 合并中途崩溃日志自动回滚** — 需先完成显式崩溃日志设计，再替代当前安全的人工审阅边界。
- **多用户账号、RBAC 与托管多租户 SaaS** — 明确不在范围；见[范围与边界](scope.md)。
- **Android 系统后台推送与 iOS 客户端** — 不在当前预览计划中。

---

## 相关文档

- [工程成熟度与完善状态](improvement-status.md) — 2026 年 12 月详细测试与构建门禁证据
- [基准评测与工程验证](benchmarks.md) — 2026 年 12 月与 Multi-SWE-bench 实测报告
- [范围与边界](scope.md) — 主动不承诺事项与工程取舍
- [CONTRIBUTING.md](../../CONTRIBUTING.md) — 贡献流程与验证门禁
- `docs/DEVELOPMENT_PLAN.md` *（仅本地工作区，已纳入 `.gitignore`）* — 内部按模块追踪的问题与打磨计划
