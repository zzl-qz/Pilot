# Pilot 文档中心

[English](../README.md) | [简体中文](README.md)

Pilot 是一款以**可审计验证、有界执行与持久化恢复**为核心设计的本机优先 AI 软件工程工作台。你的工作区文件、SQLite 事件账本、写前快照与运行时安全边界默认全部留在本地，并通过 Web、Electron 桌面端、CLI / 守护进程与 Android 客户端共享同一套状态。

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
| [首次启动指南](getting-started.md) | 环境要求、跨平台启动（`start.sh` / `start.cmd`）、选择测试工作区、配置模型与安全试用建议 |
| [功能与工作台指南](user-guide.md) | 项目与会话、`plan`/`act` 模式、斜杠命令、任务队列、审批、检查点回退、通用预览、定时任务与语音输入 |
| [配置参考](configuration.md) | `application.yaml` / `application-local.yaml`、完整环境变量速查、模型提供商配置与 `.pilot/` 数据目录结构 |
| [技能、规则与斜杠命令](skills-and-rules.md) | `AGENTS.md`、`.pilot/rules`、25 项内置技能、外部兼容技能目录发现、渐进式披露与自定义技能编写 |
| [浏览器自动化与 Ego Lite](browser-automation.md) | 内置 Playwright Chromium、外部 Chrome CDP、`/ego-browser` Ego Lite 桥接、Take Control 控制锁、人工交接、录像回放与安全护栏 |
| [核心术语表](glossary.md) | Pilot 领域核心概念的权威定义（Session、Run、Validation Ledger、Completion Bundle、Task Capsule、Worktree 等） |

### 2. 系统架构、安全与边界

| 文档 | 核心内容 |
| --- | --- |
| [系统架构概览](architecture.md) | 系统拓扑、Maven / 前端 / 桌面 / 移动端模块边界、事件溯源执行生命周期、上下文预算与核心架构不变量 |
| [范围与边界](scope.md) | 目标用户画像、明确不承诺事项与基于工程取舍的主动不覆盖范围 |
| [安全与隐私](security.md) | 权限档位、`CommandRiskGuard` 红线、OS 命令沙箱、浏览器隐私、`SecretScrubber`、数据保留与远程访问边界 |
| [MCP 信任模型](design-mcp-trust.md) | 启动配置 SHA-256 指纹、工具定义钉住（防 Rug-Pull）、防 TOCTOU 审批校验与 `READ_ONLY` 语义 |
| [Windows 命令沙箱](windows-sandbox.md) | fail-closed 受限令牌 + Low 完整性标签模型、`partial` 强度如实披露、ACL 修复/回滚与三层三档沙箱模式 |

### 3. 验证、可靠性与评测基准

| 文档 | 核心内容 |
| --- | --- |
| [与验证类工具的差异](verification-approach.md) | 为何运行时内生验证与基于产物指纹的 `STALE` 过期追踪有别于外部检查脚本 |
| [完成凭证、策略与任务交接](completion-capsule.md) | 可审计完成凭证导出、`pilot.policy.yaml` fail-closed 策略即代码与跨会话/跨模型安全交接胶囊 |
| [可靠性：持久化、重启与长稳](reliability.md) | 自动化持久性测试、`SIGKILL` 进程强杀边界、`tools/soak-local.mjs` 压测脚本与脱敏诊断导出 |
| [基准评测与工程验证](benchmarks.md) | 可复现销毁型容器 Multi-SWE-bench 交错 A/B 实测、`k=3` 重复稳定性与 0-Token 恢复冒烟 |
| [代码索引评测](index-evaluation.md) | 300 文件合成仓库与 2,839 文件真实仓库符号索引基准、查询延迟及当前局限 |
| [工程完善状态](improvement-status.md) | 基于自动化测试与实测证据的加固里程碑快照、有意后置项与一键复跑命令 |

### 4. 扩展能力、运维部署与多端客户端

| 文档 | 核心内容 |
| --- | --- |
| [API、Schema 与 SDK](api-and-sdk.md) | REST API、SSE 游标流、JSON-RPC 2.0（`/api/rpc`）、OpenAPI 3.1.0 与事件 Schema、自动生成的 TS/Python SDK 与 stdio 插件 |
| [插件契约](plugin-contracts.md) | 面向技能、钩子与外部插件（`ext.plugin_host@1`）的版本化能力契约（`Contracts.java`） |
| [部署与运维指南](deployment-and-operations.md) | Web、CLI / 守护进程、Electron 桌面端（`jlink` 自包含打包）与 Android 移动端部署；备份、离线恢复/回滚、数据保留与升级 |
| [手机审批端到端演示](mobile-approval-demo.md) | 跨端审批归属、断网重连核对与幂等回执保证的端到端验收流程 |
| [手机连电脑延迟测量](mobile-latency-measurement.md) | 使用可复现 `--measure` 测量工具对比局域网直连、跨网 P2P 与 iroh 中继延迟 |
| [故障排查与 FAQ](troubleshooting.md) | 启动、模型端点、沙箱、浏览器 / Ego Lite、手机配对与本地存储的排错清单与恢复手册 |
| [演进路线图与成熟度矩阵](roadmap.md) | 子系统成熟度总览、已完成架构里程碑、当前工程重点与已知边界 |

---

## 仓库与贡献者指南

如果你正在参与代码贡献、构建发行包或深入阅读源码机制：

| 文档 | 用途 |
| --- | --- |
| [README.md](../../README.md) · [README.zh-CN.md](../../README.zh-CN.md) | 仓库概览与快速开始 |
| [ONBOARDING.md](../../ONBOARDING.md) | 15 分钟贡献者地图：模块分层、核心链路源码位置与黄金验证命令 |
| [PROJECT_TECHNICAL_GUIDE.md](../../PROJECT_TECHNICAL_GUIDE.md) | 深度子系统技术导览与源码阅读路线 |
| [ARCHITECTURE_DECISIONS.md](../../ARCHITECTURE_DECISIONS.md) | 架构决策记录（ADR） |
| `docs/README.md` *（仅本地工作区）* | 内部工程规格与 24 份机制文档索引（`/docs/` 已纳入 `.gitignore`、不推送至 GitHub；在线浏览请见 [PROJECT_TECHNICAL_GUIDE.md](../../PROJECT_TECHNICAL_GUIDE.md) 与 [ARCHITECTURE_DECISIONS.md](../../ARCHITECTURE_DECISIONS.md)） |
| [SOURCE_ENVIRONMENT.md](../../SOURCE_ENVIRONMENT.md) | Java 25 与 Node.js 22 源码运行时自动准备机制 |
| [CONTRIBUTING.md](../../CONTRIBUTING.md) | 贡献流程、验证门禁与跨平台兼容规范 |
| [SECURITY.md](../../SECURITY.md) | 私密安全漏洞报告政策 |
| [桌面端指南](../../pilot-desktop/README.md) · [自包含发行包构建指南](../../pilot-desktop/RELEASE_PACKAGING.md) | Electron 宿主安全边界、宿主验收与三平台 `jlink` 打包 |
| [Android 与移动连接](../../pilot-mobile/README.md) | Android 伴侣应用（`0.2.7-preview`）、iroh 1.1.0 桥接与移动端构建命令 |
| [产品方向（归档）](../archive/PRODUCT_DIRECTION.md) · [通用 Agent 工作流（归档）](../archive/GENERAL_AGENT_WORKFLOW.md) | 早期产品方向与工作流历史归档 |

---

## 评测记录与文档约定

- 仓库的 `evaluation/` 目录保存自动化评测规格与带日期的阶段性验证结果（含可复现的 [Multi-SWE-bench 离线评测套件](../../evaluation/multi-swe-bench/README.zh-CN.md)）。每份报告仅对应特定提交号、模型与运行环境，查阅或引用前请务必核对日期、提交 SHA 与边界说明。
- 构建与验证命令以仓库脚本（`scripts/dev-verify.mjs`、`scripts/check-doc-links.mjs`）和 [CI 工作流](../../.github/workflows/ci.yml) 为准。
- `docs-public/images/` 中的界面截图采集自基于固定测试数据的确定性 Playwright 回归场景，不代表真实模型会话效果。
