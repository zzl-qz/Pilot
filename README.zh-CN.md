<div align="center">

<img src="docs-public/images/pilot-icon.png" width="92" height="92" alt="Pilot 应用图标">

# Pilot

**面向本机工作区的可验证 Coding 与任务执行 Agent**

在本机仓库内阅读代码、原子化编辑文件、通过 OS 级沙箱执行命令、以独立浏览器子代理与实时人工接管验证页面，并将改动与验证证据打包为可核对的完成凭证。

<p>
  <a href="https://github.com/zzl-qz/Pilot/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/zzl-qz/Pilot/actions/workflows/ci.yml/badge.svg?branch=master"></a>
  <img alt="Java 25" src="https://img.shields.io/badge/Java-25-orange?logo=openjdk&logoColor=white">
  <img alt="Spring Boot 4.0.9" src="https://img.shields.io/badge/Spring%20Boot-4.0.9-brightgreen?logo=springboot&logoColor=white">
  <img alt="React 19 + Electron 45" src="https://img.shields.io/badge/UI-React%2019%20%7C%20Electron%2045-0ea5e9">
  <img alt="Multi-SWE-bench" src="https://img.shields.io/badge/Multi--SWE--bench--flash-60.0%25%20(Java%2075.0%25)-2563eb">
  <img alt="License" src="https://img.shields.io/badge/License-Apache--2.0-blue">
  <img alt="Status" src="https://img.shields.io/badge/Status-开发预览-yellow">
</p>

<p>
  <a href="README.md">English</a> · <strong>简体中文</strong> ·
  <a href="docs-public/zh-CN/README.md">文档中心</a> ·
  <a href="docs-public/zh-CN/getting-started.md">快速开始</a> ·
  <a href="docs-public/zh-CN/architecture.md">系统架构</a> ·
  <a href="docs-public/zh-CN/benchmarks.md">基准评测</a> ·
  <a href="docs-public/zh-CN/security.md">安全与隐私</a> ·
  <a href="CHANGELOG.md">更新日志</a>
</p>

</div>

---

> **当前阶段：开发预览。** Pilot 面向受监督的本机工程开发与自动化验证。macOS（**Seatbelt**）与 Linux（**bubblewrap**）默认对工作区命令启用 OS 级文件系统沙箱，Windows 支持自动发现的受限令牌运行器。本地沙箱属于纵深防御手段，不等同于多租户虚拟机隔离。详见[安全与隐私](docs-public/zh-CN/security.md)与[范围与边界](docs-public/zh-CN/scope.md)。

## 界面展示

<p align="center">
  <img src="docs-public/images/pilot-work-product-desktop.png" alt="Pilot 桌面工作台与成果预览" width="100%">
</p>

<p align="center">
  <img src="docs-public/images/pilot-inbox-desktop.png" alt="Pilot 任务结果收件箱" width="49%">
  <img src="docs-public/images/pilot-result-detail-desktop.png" alt="Pilot 验证证据与文件差异审阅" width="49%">
</p>

<details>
<summary>窄屏移动端视图（暗色 / 浅色）</summary>
<p align="center">
  <img src="docs-public/images/pilot-result-detail-mobile.png" alt="移动端暗色主题详情" width="32%">
  <img src="docs-public/images/pilot-result-detail-light-mobile.png" alt="移动端浅色主题详情" width="32%">
</p>
</details>

<sub>*界面截图由项目 Playwright 回归套件基于模拟 API 响应与示例工作区生成，展示真实 React 工作台，不代表线上真实模型运行。*</sub>

---

## 核心工程能力

多数本地 Coding Agent 在回复「已完成」后便停步——你无从确认哪些文件发生了修改、最终编辑后是否真跑过测试，也不清楚进程中断后会留下什么脏状态。Pilot 将**验证、隔离、持久化恢复与扩展契约**直接内建到运行时：

- **可核对的执行 Harness**：内置前置代码定位（`PreFlightLocator`、增量 `CodeIndex`/`CodeGraph`、LSP 3.17 Pull 诊断与仓库简报）、消息级只读 `/plan` 与 `act` 模式切换（`Shift+Tab`）、四层前缀缓存友好上下文压缩，以及由 `pilot.policy.yaml` 驱动的运行时 `CompletionGate` / `LintGate` 门禁；验证后再修改任意文件都会自动将旧证据标记为 `STALE`。
- **事件溯源运行时与崩溃恢复**：基于 **Java 25 + Spring Boot 4.0.9 + SQLite (WAL)**。状态变化先落库为单调序列事件再广播，支持 SSE（`protocol=2`）断线游标无漏无重回放、`SIGKILL` 进程强杀接管恢复且已完成工具零副作用重放（**8/8** 恢复冒烟断言通过）、提交回执防重复执行，以及备用模型自动故障转移。
- **OS 级沙箱与纵深防线**：支持项目级与会话级三档命令沙箱（**只读** / **工作区可写** / **完全访问**），由 **macOS Seatbelt**、**Linux bubblewrap**（含 PTY 伪终端设备放行）与 **Windows 受限令牌运行器**承接；配合 `PathValidator` 符号链接越界防护、`CommandRiskGuard`、`SecretScrubber` 统一凭据脱敏，以及 **SHA-256 MCP 配置与工具定义钉住**防 Rug-Pull 篡改。
- **浏览器自动化与 Ego Lite 定向路由**：独立 Playwright `browser_agent`（无工作区文件/Shell/`evaluate` 权限），支持同源多层 `iframe` / Shadow DOM 穿透、支付页硬拦截与人工 `handoff`、毫秒级 **Take Control / Stop** 控制锁抢占和 `.replay.json` 过程录像；同时内置 **`/ego-browser`（Ego Lite）** 技能与单轮定向路由（`BrowserRuntime.forEgoSession()`），可复用用户登录态并在单轮结束后释放控制占用（`releaseTurnControl`），不改动全局浏览器引擎设置。
- **技能、规则与开放扩展**：内置 **25 个专业技能**（`pilot-core/src/main/resources/skills/`）、项目/用户规则体系，并默认兼容自动发现外部技能目录（`~/.agents/skills`、`~/.agent/skills`、`~/.claude/skills`、`~/.cursor/skills`），支持无显式 `command` 外部技能按 `/<name>` 回落唤起；提供跨进程 stdio JSON-RPC 2.0 插件宿主（`examples/plugins/`）与单源 OpenAPI / JSON Schema / TypeScript / Python SDK 生成器（`scripts/gen-schema.mjs`）。
- **多智能体、定时任务与检查点**：支持并行子代理（`dispatch` / `spawn`）、自定义子代理角色与 git worktree 隔离、5 段 Cron 定时任务、文件/工作区检查点与事务回退，以及结构化完成凭证。
- **多协议模型与全端工作台**：原生支持 **OpenAI Chat Completions**、**OpenAI Responses**、**Anthropic Messages** 与 **Gemini** 流式及 Prompt Caching，并支持免密钥自动发现本地模型服务（**Ollama**、**LM Studio**、**llama.cpp**、**vLLM**）；覆盖 **Web 工作台**（React 19 + 双会话分屏 + 内联多格式 IDE + 单行侧栏状态提示）、**Electron 45 桌面宿主**（含 `jlink` 三平台自包含打包）及可选 **Android 伴侣客户端**（`0.2.7-preview`，基于 `iroh 1.1.0` 加密 QUIC）。

---

## 系统架构

```mermaid
flowchart LR
    UI["Web / Electron 45 / Android<br/>SSE protocol=2 · Diff 审阅 · 实时接管"] <-->|"REST + JSON-RPC + SSE"| Server["pilot-server (Spring Boot 4.0.9)<br/>SQLite WAL · 崩溃恢复 · 定时任务 · 验证账本"]
    Server <--> Core["pilot-core (Java 25，零 Spring 依赖)<br/>AgentLoop · 上下文预算 · 完成门禁 · 25 个内置技能"]
    Core --> Kit["pilot-kit (公共底座)<br/>模型协议适配 · SchemaGen · 插件宿主 · Checks"]
    Core --> Exec["沙箱与安全防线<br/>Seatbelt · bubblewrap · Windows 运行器 · PathValidator"]
    Core --> Ext["扩展与浏览器<br/>MCP (SHA-256 钉住) · Playwright · Ego Lite 桥接"]
```

### 仓库模块总览

| 模块 | 技术栈 | 核心职责 | 模块文档 |
| --- | --- | --- | --- |
| [`pilot-kit/`](pilot-kit/README.md) | Java 25 | 零 Spring 公共底座：模型 Wire 协议适配、JSON-RPC 分发器、类型化工具绑定、Schema 生成原语、跨进程 `PluginHost`、`Checks`/`Copies` | [模块说明](pilot-kit/README.md) |
| [`pilot-core/`](pilot-core/README.md) | Java 25 | 零框架核心引擎：`AgentLoop`、四层上下文压缩、工具集、`OsSandbox`、`CodeIndex`/`CodeGraph`、MCP 信任库、验证门禁与 25 个内置技能 | [模块说明](pilot-core/README.md) |
| [`pilot-server/`](pilot-server/README.md) | Spring Boot 4.0.9 | 运行时宿主：按领域组织的 REST/SSE/JSON-RPC 接口、SQLite WAL 存储、崩溃恢复、多智能体编排、定时调度与移动连接桥监督 | [模块说明](pilot-server/README.md) |
| [`pilot-web/`](pilot-web/README.md) | React 19, TS 6, Vite 6 | 工作台前端（`pilot-web/frontend/`）：模块化 Zustand/Immer 状态层、CodeMirror 6 内联 IDE、分屏审阅、浏览器镜像与 Playwright 回归套件 | [模块说明](pilot-web/README.md) |
| [`pilot-desktop/`](pilot-desktop/README.md) | Electron 45.2.1 | 桌面宿主：IPC 安全边界、系统托盘、置顶审批提醒窗、内置浏览器控制锁与 `jlink` 三平台自包含打包 | [模块说明](pilot-desktop/README.md) · [发行打包](pilot-desktop/RELEASE_PACKAGING.md) |
| [`pilot-mobile/`](pilot-mobile/README.md) | Kotlin 2.2, Gradle 8.11.1, Android | 可选 Android 客户端（`0.2.7-preview`，API 26–35）与 JVM/`iroh 1.1.0` QUIC 移动连接桥，支持异地查看与审批 | [模块说明](pilot-mobile/README.md) |
| [`sdk/`](sdk/README.md) | TypeScript & Python | 由 Java 源码自动生成的 JSON-RPC 2.0 客户端（`sdk/ts/`、`sdk/python/`），与 `schema/openapi.json`、`schema/events.schema.json` 保持单源同步 | [SDK 说明](sdk/README.md) |
| [`examples/`](examples/README.md) | Node.js & Python | 可直接运行的 stdio JSON-RPC 2.0 示例插件（`hello-ts`、`hello-py`），演示免重启热加载自定义工具 | [示例说明](examples/README.md) |

详细时序图、状态机与模块不变量见 [docs-public/zh-CN/architecture.md](docs-public/zh-CN/architecture.md)。

---

## 快速开始

### 1. 克隆与启动

```sh
git clone https://github.com/zzl-qz/Pilot.git
cd Pilot
```

**macOS / Linux：**

```sh
bash start.sh
```

**Windows（PowerShell / 命令提示符）：**

```powershell
.\start.cmd
```

> **Windows 提示**：请勿在 Windows Git Bash 中运行 `start.sh`，应使用 PowerShell 或命令提示符运行 `.\start.cmd`（或 `scripts\start.ps1`）。

首次启动会自动将锁定版本的私有 **Temurin JDK 25** 与 **Node.js 22** 准备到 `.pilot/bootstrap`（不修改系统全局 `JAVA_HOME` 或 `PATH`），构建并校验后端后在 **`http://127.0.0.1:9999`** 启动工作台（桌面依赖就绪时同步启动 Electron 窗口）。如需仅预热环境不启动服务，可设置 `PILOT_START_CHECK_ONLY=true`。

### 2. 配置模型并安全试用

建议先在可丢弃的测试仓库内将权限切至 `ASK` 或 `READ_ONLY`（或按 `Shift+Tab` 切入只读 `/plan` 模式）。你可以直接使用 **Mock 模式**（免密钥）体验界面、一键扫描本机模型服务（**Ollama / LM Studio / llama.cpp / vLLM**），或传入线上模型配置：

**macOS / Linux：**

```sh
PILOT_MODEL_API_KEY="your-api-key" \
PILOT_MODEL_ENDPOINT="https://api.openai.com/v1/chat/completions" \
PILOT_MODEL_MODEL="gpt-4o-mini" \
PILOT_WORKSPACE="/path/to/test-repo" \
bash start.sh
```

**Windows（PowerShell）：**

```powershell
$env:PILOT_MODEL_API_KEY = "your-api-key"
$env:PILOT_MODEL_ENDPOINT = "https://api.openai.com/v1/chat/completions"
$env:PILOT_MODEL_MODEL = "gpt-4o-mini"
$env:PILOT_WORKSPACE = "C:\path\to\test-repo"
.\start.cmd
```

严禁将 API 密钥提交进 Git；本机密钥请写入已被忽略的 `pilot-server/src/main/resources/application-local.yaml` 或通过环境变量传入。详见[首次启动指南](docs-public/zh-CN/getting-started.md)与[配置参考](docs-public/zh-CN/configuration.md)。

---

## 基准评测与验证

Pilot 在官方 **[ByteDance-Seed/Multi-SWE-bench-flash](https://huggingface.co/datasets/ByteDance-Seed/Multi-SWE-bench-flash)** 40 题分层子集（Java 20 + TypeScript 20，覆盖 7 个开源仓库；评测前 **40/40 Golden Patch 自检通过**）上执行严格防泄题离线评测（销毁型容器删光 `/home/*.patch` 与未来 git 历史，**0/104 作弊违规**，官方 `multi_swe_bench` 串行验收，`--workers 1`）。

**固定同模型（`gpt-6.1-sol`）严格交错 A/B 对照**（优化前 `v0-0caa2257` vs 优化后 `v1-9b862d35`）：

| 指标 | `v0-0caa2257`（优化前） | `v1-9b862d35`（优化后） | 变化 |
| --- | ---: | ---: | ---: |
| **官方标准 `pass@1`** (95% Wilson CI) | **50.0%** (20/40) | **60.0%** (24/40) | **+10.0 pp** |
| **严格端到端 `COMPLETED & Pass`** | **45.0%** (18/40) | **57.5%** (23/40) | **+12.5 pp** |
| — **Java 子集**（20 题：Jackson / Gson / Jib） | 50.0% (10/20) | **75.0%** (15/20) | **+25.0 pp（5 胜 0 负）** |
| **首次编辑前定位轮次** | 9.87 | **5.85** | **-40.7%** |
| **平均模型请求轮次 / 题** | 29.0 | **23.1** | **-20.3%** |
| **重复稳定性**（`v1`，12 题 × `k=3`） | — | **`avg@3 55.6%` / `pass^3 50.0%`** | **11/12 题零方差** |
| **进程强杀与 SSE 恢复冒烟**（0-token） | — | **8 / 8 断言通过** | 工具副作用零重放 |

> **透明边界**：评测使用中转端点 `gpt-6.1-sol`，40 题全集双侧精确 McNemar `p = 0.289`（官方）/ `0.180`（严格），Java 20 题 `p = 0.0625`（5 胜 0 负）；结果仅衡量固定模型下的 Harness 工程增量，不作跨模型榜单横比。完整方法论、逐题矩阵与复现脚本见 [docs-public/zh-CN/benchmarks.md](docs-public/zh-CN/benchmarks.md) 与 [evaluation/multi-swe-bench/README.zh-CN.md](evaluation/multi-swe-bench/README.zh-CN.md)。

---

## 文档导航

访问完整双语公开文档中心：**[docs-public/zh-CN/README.md](docs-public/zh-CN/README.md)**（简体中文）或 **[docs-public/README.md](docs-public/README.md)**（English）：

| 主题分类 | 文档入口 |
| --- | --- |
| **上手与日常使用** | [首次启动指南](docs-public/zh-CN/getting-started.md) · [用户手册](docs-public/zh-CN/user-guide.md) · [配置参考](docs-public/zh-CN/configuration.md) · [故障排查](docs-public/zh-CN/troubleshooting.md) · [术语表](docs-public/zh-CN/glossary.md) |
| **能力与扩展机制** | [技能与规则](docs-public/zh-CN/skills-and-rules.md) · [浏览器自动化与 Ego Lite](docs-public/zh-CN/browser-automation.md) · [API 与 SDK 参考](docs-public/zh-CN/api-and-sdk.md) · [插件契约](docs-public/zh-CN/plugin-contracts.md) |
| **架构与部署运维** | [系统架构概览](docs-public/zh-CN/architecture.md) · [部署与运维](docs-public/zh-CN/deployment-and-operations.md) · [可靠性与恢复](docs-public/zh-CN/reliability.md) · [源码环境自动准备](SOURCE_ENVIRONMENT.md) |
| **安全与隔离边界** | [安全与隐私](docs-public/zh-CN/security.md) · [MCP 信任模型](docs-public/zh-CN/design-mcp-trust.md) · [Windows 沙箱说明](docs-public/zh-CN/windows-sandbox.md) · [范围与边界](docs-public/zh-CN/scope.md) · [安全报告政策](SECURITY.md) |
| **验证与评测** | [基准评测报告](docs-public/zh-CN/benchmarks.md) · [与验证类工具的差异](docs-public/zh-CN/verification-approach.md) · [完成凭证与策略](docs-public/zh-CN/completion-capsule.md) · [索引评测](docs-public/zh-CN/index-evaluation.md) · [改进状态追踪](docs-public/zh-CN/improvement-status.md) · [路线图](docs-public/zh-CN/roadmap.md) |
| **移动端协作** | [Android 客户端与连接桥](pilot-mobile/README.md) · [移动审批演示](docs-public/zh-CN/mobile-approval-demo.md) · [移动延迟测量](docs-public/zh-CN/mobile-latency-measurement.md) |
| **工程开发与治理** | [新人接手地图](ONBOARDING.md) · [项目技术导览](PROJECT_TECHNICAL_GUIDE.md) · [架构决策记录](ARCHITECTURE_DECISIONS.md) · [代码整洁规范](CODE_STANDARDS.md) · [贡献指南](CONTRIBUTING.md) · [更新日志](CHANGELOG.md) |

---

## 本地开发与验证

完整三平台 CI 覆盖 Linux、Windows 与 macOS（[`.github/workflows/ci.yml`](.github/workflows/ci.yml)）。在仓库根目录执行：

```sh
# 跨平台快速日常自检（文档链接、质量规则同步、前端 check/unit、桌面单测、后端编译与 Spotless）
node scripts/dev-verify.mjs --quick

# 本地全量验证（文档 + 前端 + 桌面 + 完整 Maven verify）
node scripts/dev-verify.mjs --all

# 分项验证命令
sh mvnw -B -ntp verify                       # 完整 Maven 构建与测试（macOS / Linux）
.\mvnw.cmd -B -ntp verify                    # 完整 Maven 构建与测试（Windows）
node scripts/check-doc-links.mjs             # 校验仓库文档相对链接
node scripts/quality-gate.mjs --base HEAD~1  # 变更行质量门禁（对齐 CI）
node scripts/gen-schema.mjs --check          # 校验单源 Schema 与 SDK 产物同步状态
```

模块级测试套件与三平台验证说明见 [ONBOARDING.md](ONBOARDING.md) 与 [CONTRIBUTING.md](CONTRIBUTING.md)。

---

## 安全、支持与社区

- **安全漏洞**：严禁在公开 Issue 中粘贴 API 密钥、访问令牌或可利用漏洞细节，请按 [SECURITY.md](SECURITY.md) 流程私下报告。
- **使用支持**：排障流程、脱敏诊断包导出（`设置 → 诊断`）及提单建议见 [SUPPORT.md](SUPPORT.md)。
- **参与贡献**：欢迎提交缺陷报告、文档改进与 Pull Request，提交前请阅读 [CONTRIBUTING.md](CONTRIBUTING.md) 与[行为准则](CODE_OF_CONDUCT.md)。
- **更新记录**：阶段里程碑与重要演进见 [CHANGELOG.md](CHANGELOG.md)。

## 许可证

Pilot 自有源码与文档采用 [Apache License 2.0](LICENSE) 开源许可。第三方组件保留其各自许可证。
