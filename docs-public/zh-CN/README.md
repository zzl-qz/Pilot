# Pilot 文档中心

[English](../README.md) | [简体中文](README.md)

> 最后更新：2026-12-15

Pilot 是一款以**可审计验证、有界执行与持久化恢复**为核心设计的本机优先 AI 软件工程工作台。你的工作区文件、SQLite WAL 事件账本、Shadow Git 快照与运行时安全边界默认全部留在本地，并在 Web、Electron 桌面端、无头 CLI / 守护进程、ACP 桥接与 Android 客户端之间共享同一套状态。

---

## 界面导览（2026 年 12 月工作台）

![Pilot 深色桌面工作台：含已验证成果检查器与绿色验证状态条](../images/pilot-work-product-desktop.png)
*Wave 4 深色桌面工作台：多项目侧边栏（单行状态圆环与时间戳）、已完成轮次验证状态条，以及右侧「成果」检查器展示已验证的 Markdown 验收报告。*

![Pilot 浅色桌面工作台：含实时流式运行、对比表格、带复制按钮的代码块与底部状态栏](../images/pilot-workbench-light-desktop.png)
*日间浅色主题工作台：实时流式回复、结构化 Markdown 指标表格、带 `CopyButton` 的 TypeScript 代码块、已改动文件汇总条，以及底部沙箱/模型/上下文预算状态栏。*

---

## 按角色选择阅读路线

按你当前要解决的问题挑选路线即可，无需从头到尾一次读完全部文档。

| 角色 / 场景 | 推荐阅读顺序 |
| --- | --- |
| **新用户**（首次本机试用） | [首次启动指南](getting-started.md) → [功能与工作台指南](user-guide.md) → [安全与隐私](security.md) → [故障排查与 FAQ](troubleshooting.md) |
| **进阶用户**（工作流、技能与浏览器） | [功能与工作台指南](user-guide.md) → [技能、规则与斜杠命令](skills-and-rules.md) → [浏览器自动化与 Ego Lite](browser-automation.md) → [完成凭证、策略与任务交接](completion-capsule.md) |
| **自托管与运维人员**（部署、备份、移动端） | [配置参考](configuration.md) → [部署与运维指南](deployment-and-operations.md) → [可靠性：持久化、重启与长稳](reliability.md) → [故障排查与 FAQ](troubleshooting.md) |
| **扩展与 SDK 开发者**（API、插件、MCP） | [系统架构概览](architecture.md) → [API、Schema 与 SDK](api-and-sdk.md) → [插件契约](plugin-contracts.md) → [MCP 信任模型](design-mcp-trust.md) |
| **安全与工程评审者**（边界与实测证据） | [范围与边界](scope.md) → [安全与隐私](security.md) → [Windows 命令沙箱](windows-sandbox.md) → [与验证类工具的差异](verification-approach.md) → [基准评测与工程验证](benchmarks.md) |

---

## 文档总目录

### 1. 快速上手与日常使用

| 文档 | 核心内容 |
| --- | --- |
| [首次启动指南](getting-started.md) | 环境要求、跨平台启动（`start.sh` / `start.cmd`）、12 家提供商模型配置、安全试用流程与本机默认策略 |
| [功能与工作台指南](user-guide.md) | 项目管理、Antigravity/Codex 侧边栏状态、Doro 任务工作台、Wave 4 UI 与生成式 UI 卡片、`plan`/`act` 模式、输入框徽章、`write_file`/检查点、定时任务与语音输入 |
| [配置参考](configuration.md) | `application.yaml` / `application-local.yaml`、完整环境变量速查、12 家提供商模型端点与 `.pilot/` 数据目录结构 |
| [技能、规则与斜杠命令](skills-and-rules.md) | `AGENTS.md`、`.pilot/rules`、25 项内置技能、外部兼容用户技能目录发现、渐进式披露、`/<name>` 回落与自定义技能编写 |
| [浏览器自动化与 Ego Lite](browser-automation.md) | 内置 Playwright Chromium（三锚点 v2、ARIA 脱敏、网络 Mock）、外部 Chrome CDP、`/ego-browser` Ego Lite 桥接、Take Control、人工交接与过程录像 |
| [核心术语表](glossary.md) | Pilot 领域核心概念的权威定义（Session、Run、助手消息块 v3、本地抽取式压缩、Validation Ledger、Doro 工作台等） |

### 2. 系统架构、安全与边界

| 文档 | 核心内容 |
| --- | --- |
| [系统架构概览](architecture.md) | 系统拓扑、Maven / 前端 / 桌面 / 移动端模块边界、SSE v3（`protocol=3`）、12 提供商 `ModelAdapter`、上下文压缩与核心架构不变量 |
| [范围与边界](scope.md) | 目标用户画像、明确不承诺事项与基于代码库工程取舍的主动不覆盖范围 |
| [安全与隐私](security.md) | 权限档位（`AUTO` / `AUTO_EDIT` / `ASK` / `READ_ONLY`）、`CommandRiskGuard` 红线、OS 命令沙箱、浏览器隐私、`SecretScrubber`、数据保留与远程访问边界 |
| [MCP 信任模型](design-mcp-trust.md) | 启动配置 SHA-256 指纹、工具定义钉住（防 Rug-Pull）、防 TOCTOU 审批校验与 `READ_ONLY` 语义 |
| [Windows 命令沙箱](windows-sandbox.md) | fail-closed 受限令牌 + Low 完整性标签模型、`partial` 强度如实披露、共享缓存 SID 提速、ACL 修复/回滚与三层三档沙箱模式 |

### 3. 验证、可靠性与评测基准

| 文档 | 核心内容 |
| --- | --- |
| [与验证类工具的差异](verification-approach.md) | 运行时内生验证、基于产物指纹的 `STALE` 过期追踪、宿主机侧浏览器保存归因与多生态收尾纪律 |
| [完成凭证、策略与任务交接](completion-capsule.md) | 可审计完成凭证导出、`pilot.policy.yaml` fail-closed 策略即代码、统一 Diff 检查与跨会话/跨模型安全交接胶囊 |
| [可靠性：持久化、重启与长稳](reliability.md) | 自动化持久性测试、12 月 12 日 104 项可靠性审计、`SIGKILL` 进程强杀边界、`verify-model-continuity.mjs`、`tools/soak-local.mjs` 与脱敏诊断导出 |
| [基准评测与工程验证](benchmarks.md) | 2026 年 12 月 Flash V0→V1→V2 内核/KV-Cache A/B、Wave 4 视觉 QA（`APPROVE`）、本地上下文与多模型适配试验，以及 11 月 27 日 Multi-SWE-bench-flash 基线 |
| [代码索引与定位评测](index-evaluation.md) | 300 文件合成仓库与 2,839 文件真实仓库 `CodeIndex` 基准、`PreFlightLocator`（`0–7 ms`）、`InlineCodeDiagnostics` 与 LSP 3.17 / `RepoMap` |
| [多 Agent Trace 离线飞轮](trace-flywheel.md) | 跨平台只读 6 大 Agent Trace 归一化、统一口径 KV Cache / 并行度 / 编辑命中率分析、脱敏回归样本导出与 Git 提交存活率统计 |
| [工程成熟度与完善状态](improvement-status.md) | 2026 年 12 月基于自动化测试与实测证据的加固与构建门禁总账、有意后置项与复跑命令 |

### 4. 扩展能力、运维部署与多端客户端

| 文档 | 核心内容 |
| --- | --- |
| [API、Schema 与 SDK](api-and-sdk.md) | REST API、SSE v3（`protocol=3`）游标流、JSON-RPC 2.0（`/api/rpc`）、无头 CLI（`exec / -p`）、ACP 桥接、OpenAPI/事件 Schema、TS/Python SDK 与 stdio 插件 |
| [插件契约](plugin-contracts.md) | 面向技能、钩子与外部插件（`ext.plugin_host@1`）的版本化能力契约（`Contracts.java`） |
| [部署与运维指南](deployment-and-operations.md) | Web、无头 CLI / 守护进程、Electron 桌面端（`jlink` 自包含打包）、Android 客户端部署、定时任务、备份、离线恢复/回滚、保留策略与升级 |
| [手机审批端到端演示](mobile-approval-demo.md) | 跨端审批归属、断网重连核对、深浅双色移动端收件箱与幂等回执保证的端到端验收流程 |
| [手机连电脑延迟测量](mobile-latency-measurement.md) | 使用可复现 `--measure` 测量工具对比局域网直连、跨网 P2P 与 iroh 中继延迟 |
| [故障排查与 FAQ](troubleshooting.md) | 启动、模型端点、沙箱、浏览器 / Ego Lite、手机配对与本地存储的排错清单与恢复手册 |
| [演进路线图与成熟度矩阵](roadmap.md) | 2026 年 12 月子系统成熟度总览、已完成架构里程碑、近期工程重点与已知边界 |

---

## 仓库与贡献者指南

如果你正在参与代码贡献、构建发行包或深入阅读源码机制：

| 文档 | 用途 |
| --- | --- |
| [README.md](../../README.md) · [README.zh-CN.md](../../README.zh-CN.md) | 仓库概览、2026 年 12 月界面画廊与快速开始 |
| [ONBOARDING.md](../../ONBOARDING.md) | 15 分钟贡献者地图：模块分层、核心链路源码位置与验证命令 |
| [PROJECT_TECHNICAL_GUIDE.md](../../PROJECT_TECHNICAL_GUIDE.md) | 深度子系统技术导览与源码阅读路线 |
| [ARCHITECTURE_DECISIONS.md](../../ARCHITECTURE_DECISIONS.md) | 架构决策记录（ADR） |
| `docs/README.md` *（仅本地工作区）* | 内部工程规格与机制文档索引（`docs/mechanisms/`，已纳入 `.gitignore`，不推送至 GitHub） |
| [SOURCE_ENVIRONMENT.md](../../SOURCE_ENVIRONMENT.md) | Java 25 与 Node.js 22 源码运行时自动准备机制 |
| [CONTRIBUTING.md](../../CONTRIBUTING.md) | 贡献流程、验证门禁与跨平台兼容规范 |
| [SECURITY.md](../../SECURITY.md) | 私密安全漏洞报告政策 |
| [桌面端指南](../../pilot-desktop-tauri/README.md) · [自包含发行包构建脚本](../../scripts/package-desktop-release.mjs) | Tauri v2 宿主安全边界、宿主验收与三平台 `jlink` 打包 |
| [Android 与移动连接](../../pilot-mobile/README.md) | Android 伴侣应用（`0.2.7-preview`）、iroh 1.1.0 桥接与移动端构建命令 |
| [产品方向（归档）](../archive/PRODUCT_DIRECTION.md) · [通用 Agent 工作流（归档）](../archive/GENERAL_AGENT_WORKFLOW.md) | 早期产品方向与工作流历史归档 |

---

## 评测记录与文档约定

- 仓库的 `evaluation/` 目录保存自动化评测工具与带日期的验证报告，包括 2026 年 12 月 [Flash V2 最终报告](../../evaluation/V2_FINAL_FLASH_2026-12-08.md)、[Wave 4 视觉 QA 报告](../../evaluation/WAVE4_VISUAL_QA_REPORT_2026-12-08.md)、[本地上下文试验](../../evaluation/LOCAL_CONTEXT_2026-12-12.md)、[多模型适配审计](../../evaluation/MODEL_ADAPTATION_2026-12-12.md)、[本地 Agent 质量审计](../../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md)，以及可复现的 [Multi-SWE-bench 离线评测套件](../../evaluation/multi-swe-bench/README.zh-CN.md)。每份报告仅对应特定提交号、模型与运行环境，查阅或引用前请务必核对日期、提交 SHA 与边界说明。
- 构建与验证命令以仓库脚本（`scripts/dev-verify.mjs`、`scripts/check-doc-links.mjs`）和 [CI 工作流](../../.github/workflows/ci.yml) 为准。
- `docs-public/images/` 中的界面截图均为基于当前 2026 年 12 月 `pilot-web/frontend` 工作台与脱敏示例数据直接渲染的高清 Retina（`@2x`）实拍，不含私有路径、真实密钥或真实模型会话。
