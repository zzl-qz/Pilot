# 演进路线图与成熟度矩阵

[English](../roadmap.md) | [简体中文](roadmap.md)

> 最后更新：2026-12-15

本路线图如实反映 Pilot **当前的真实代码库状态**——明确区分哪些能力已完成并经测试验证，哪些项被有意后置，以及哪些路径仍在推进跨平台物理实机验证。

---

## 1. 子系统成熟度矩阵

| 子系统 | 成熟度 | 代码依据与已知边界 |
| --- | --- | --- |
| **核心 Agent 循环与前缀缓存治理（`pilot-core`）** | **成熟** | 事件溯源循环、前置定位、四层滞回 `ContextBudget`、两段式压缩、OpenAI Chat/Responses 与 Anthropic SSE 流式、Multi-SWE-bench 交错 A/B 验证（官方 `pass@1` `+10.0 pp`，首次编辑前请求数 `-40.7%`）。 |
| **运行时内生验证与完成凭证** | **成熟** | `ValidationLedger`、`WorkspaceFingerprint` 过期（`STALE`）追踪、`pilot.policy.yaml`、JSON/Markdown 完成凭证以及任务胶囊导出/导入 API。*（导入胶囊 UI 目前仍以 API 为主。）* |
| **持久化、崩溃恢复与备份恢复** | **成熟** | SQLite WAL 事件存储、SSE 游标回放、崩溃恢复测试（含真实进程级 `SIGKILL` 用例）、只读长稳压测（`29,481` 请求 / `0` 错误）、校验备份与离线 `maintenance restore/rollback`。 |
| **权限、MCP 信任与插件契约** | **成熟** | 四档权限模式、`CommandRiskGuard`、SHA-256 `configHash` + `toolHash` MCP 钉住、15 条已发布能力契约（`Contracts.java`）以及进程外 stdio 插件（`ext.plugin_host@1`）。 |
| **技能、项目规则与斜杠模式** | **成熟** | `AGENTS.md` + `@import` + `.pilot/rules`、25 项内置技能、外部兼容用户目录发现（`~/.agents`、`~/.agent`、`~/.claude`、`~/.cursor`）、三级渐进式披露、输入框徽章与 `/<name>` 回落。 |
| **浏览器自动化与 Ego Lite 桥接** | **活跃 / 已验证** | 隔离 `browser_agent`、Playwright Chromium、回环 CDP、Ego Lite（`EgoBrowserBackend`、`/ego-browser`、`releaseTurnControl()`）、Take Control、人工 `handoff`、`.replay.json` 帧标注与支付硬拦截。 |
| **OS 命令沙箱** | **按平台就绪** | 全局 / 项目 / 会话三层 `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS`。Windows 受限令牌运行器实现 fail-closed（`partial` 强度）及 ACL 修复/回滚；macOS Seatbelt 与 Linux bubblewrap 覆盖单元测试矩阵与平台 CI。 |
| **Web 工作台与 Electron 桌面端** | **活跃 / 已验证** | React 19 + TypeScript 6 模块化工作台、CodeMirror 6、通用预览、侧边栏状态 UI、Electron 45 宿主（`workbench-security.mjs`）及 `jlink` 自包含打包器。*（签名原生安装器与自动更新后置。）* |
| **Android 伴侣客户端（`0.2.7-preview`）** | **预览** | iroh 1.1.0 加密 QUIC P2P/中继、幂等回执（`pilot/remote/2`）、断网核对、跨网络真机测试已完成。*（暂不支持系统后台推送与 iOS；三拓扑延迟采集持续推进。）* |
| **代码索引（`CodeIndex` / `CodeGraph`）** | **活跃** | 跳过 `.pilot-eval`/`.pilot-maintenance` 后，2,839 文件热查询达 `36–55 µs`。*（标识符级引用匹配；全树增量刷新哈希约 `2.2s`。）* |

---

## 2. 近期已完成里程碑（源自仓库提交历史）

- **Ego Lite 浏览器集成与技能定向路由**：落地 `BrowserBackend.releaseTurnControl()`、`BrowserRuntime.forEgoSession()`、`EgoBrowserBackend` + `ego-bridge-template.mjs`、内置 `ego-browser` 技能，以及自动切至 `act` 模式的单轮 `/ego-browser` 路由。
- **外部技能兼容发现与输入框交互升级**：自动扫描 `~/.agents/skills`、`~/.agent/skills`、`~/.claude/skills` 与 `~/.cursor/skills`，无显式 `command` 技能自动回落 `/<name>`，落地输入框技能/模式徽章与精简侧边栏会话状态指示器。
- **三层 fail-closed 命令沙箱与诊断升级**：支持全局 / 项目 / 会话三层三档沙箱模式、Windows ACL 修复与回滚脚本、共享缓存固定 SID 提速（`~37s → ~0.5s`），以及实时诊断页与脱敏导出包。
- **真实强杀崩溃验证与代码库模块化**：新增进程级 `SIGKILL` 测试（`CommandTaskManagerHardKillTest`、`GitWorktreesMergeCrashTest`），模块化拆分前端 `store/` / `api/` / CSS，统一 `scripts/dev-verify.mjs`，并落地 OpenAPI / 事件 Schema 与 TS/Python SDK 自动生成（`scripts/gen-schema.mjs`）。
- **Harness 工程纪律演进（`openspec/changes/`）**：完成 `align-mature-agent-loop`、`evidence-guided-investigation`、`optimize-prompt-cache-stability`、`tighten-harness-discipline`、`harden-agent-and-export-session`、`reduce-agent-friction` 与 `production-ui-polish` 等多轮变更。

---

## 3. 近期工程重点

立足本地工作区迭代清单 `docs/DEVELOPMENT_PLAN.md`（`/docs/` 已纳入 `.gitignore`，仅本地维护）以及仓库内已追踪的 [`benchmarks.md`](benchmarks.md) 与 [`improvement-status.md`](improvement-status.md)：

1. **TypeScript 与 Monorepo 验证打磨**：修复 Multi-SWE-bench Trace 审计暴露出的缺口（在 `CompletionGate` 中识别 Mocha / 自定义 monorepo 测试脚本，并在写后 lint 中优先调用仓库本地 `node_modules/.bin` / `pnpm exec`）。
2. **跨平台物理实机验证**：持续扩展 Windows、Linux 桌面与 macOS 物理机验证记录（`node scripts/verify-desktop-host.mjs`）以及三类网络拓扑的移动端延迟基线表（`--measure`）。
3. **交接与运维工作台补齐**：在已有胶囊导出入口旁补齐一等 UI 导入流程，并持续收敛 `docs/plans/` 追踪的各模块清单。
4. **超大 Monorepo 索引优化**：评估磁盘持久化符号索引或 `mtime` 快路径，将大型仓库的增量刷新压至 1 秒以内。

---

## 4. 有意后置项（不在当前范围）

- **签名原生安装器、自动更新与自动版本回滚** — 排期至正式产品分发阶段。
- **worktree 合并中途崩溃日志自动回滚** — 需先完成显式崩溃日志设计，再替代当前安全的人工审阅边界。
- **多用户账号、RBAC 与托管多租户 SaaS** — 明确不在范围；见[范围与边界](scope.md)。
- **Android 系统后台推送与 iOS 客户端** — 不在当前预览计划中。

---

## 相关文档

- [工程完善状态](improvement-status.md) — 近期加固项的详细自动化测试证据
- [基准评测与工程验证](benchmarks.md) — Multi-SWE-bench 实测结果与 Trace 驱动后续项
- [范围与边界](scope.md) — 主动不承诺事项与工程取舍
- [CONTRIBUTING.md](../../CONTRIBUTING.md) — 贡献流程与验证门禁
- `docs/DEVELOPMENT_PLAN.md` *（仅本地工作区，不随仓库推送）* — 内部按模块追踪的问题与打磨计划
