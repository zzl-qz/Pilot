# 系统架构概览

[English](../architecture.md) | [简体中文](architecture.md)

> 最后更新：2026-12-15

Pilot 在架构上严格划分四层边界：**共享线协议与 Schema 基础库（`pilot-kit`）**、**零框架依赖的 Agent 核心引擎与契约层（`pilot-core`）**、**持久化状态机、HTTP/SSE/JSON-RPC 编排与运行时装配层（`pilot-server`）**，以及**多端人机协同界面与客户端（`pilot-web`、`pilot-desktop`、`pilot-mobile`、CLI / SDK）**。

---

## 1. 整体架构图

```mermaid
flowchart TB
    subgraph Clients["多端人机协同界面与客户端"]
        Web["React 19 / TypeScript Web 端 (pilot-web，Wave 4 设计系统)"]
        Desktop["Electron 45 桌面壳 (pilot-desktop)"]
        Mobile["Android Compose 客户端 + iroh 1.1.0 (pilot-mobile)"]
        SDK["无头 CLI (exec/-p)、ACP 桥接与自动生成 TS / Python SDK"]
    end

    subgraph Server["pilot-server (Spring Boot 4.0.9 · Java 25)"]
        API["REST API、SSE v3 (protocol=3) 与 JSON-RPC 2.0 (/api/rpc)"]
        Session["SessionService、RunStarter 与工作流编排器"]
        Store["SQLite WAL 事件存储与 Shadow Git 写前快照"]
        Val["ValidationLedger、成果与完成凭证"]
        Approval["InMemoryApprovalBroker (Future 挂起)"]
        BrowserSvc["BrowserRuntime (Playwright / CDP / Ego Lite 桥接)"]
        SkillsSvc["SkillService 与 PluginBundleService"]
    end

    subgraph Core["pilot-core (零 Spring 依赖引擎)"]
        Loop["AgentLoop + PreFlightLocator + InlineCodeDiagnostics + GoalPolicy"]
        Budget["ContextBudget (四层滞回与本地抽取式压缩)"]
        Gates["CompletionGate 与 LintGate"]
        Proto["ModelClient 与 12 提供商 ModelAdapter (OpenAI / Anthropic / Gemini / Chat)"]
        Tools["ToolExecutor (edit/write_file) + PathValidator + CommandRiskGuard + LspPool"]
        Sandbox["OsSandbox (Seatbelt / bubblewrap / Windows 受限运行器)"]
        MCP["McpManager + McpTrustPolicy (SHA-256 钉住)"]
    end

    subgraph Kit["pilot-kit (共享基础库)"]
        Wire["RpcDispatcher、PageResult、Checks 与 TsEmitter"]
    end

    Web & Desktop & Mobile & SDK <-->|"REST / JSON-RPC + SSE 游标续传"| API
    API --> Session
    Session --> Store
    Session --> Approval
    Session --> Loop
    Session --> SkillsSvc
    Loop --> Budget
    Loop --> Proto
    Loop --> Gates
    Loop --> Tools
    Tools --> Sandbox
    Tools --> MCP
    Tools --> BrowserSvc
    Session --> Val
    Val --> Store
    Server --> Kit
    Core --> Kit
```

---

## 2. 模块边界划分

Pilot 的 Maven 多模块工程包含 **4 个** JVM / Web 模块，并配套 Electron 桌面壳、Android / Gradle 移动端、Schema 规格与自动生成 SDK：

| 模块 / 目录 | 技术栈 | 核心职责 |
| --- | --- | --- |
| `pilot-kit/` | Java 25（零 Spring） | 共享工具（`Checks`、`Copies`）、JSON-RPC 2.0 分发器（`RpcDispatcher`）、分页（`PageResult`）及 Schema / TypeScript 生成器（`TsEmitter`）。 |
| `pilot-core/` | Java 25（零 Spring） | Agent 执行循环、提示词库、25 项内置技能、`ContextBudget` 与自动本地抽取式压缩、统一 12 提供商 `ModelAdapter`（OpenAI/Codex、Anthropic、Gemini、DeepSeek、GLM + 7 家 Chat 提供商）、工具契约（`edit_file`、`write_file`）、`PreFlightLocator`、`InlineCodeDiagnostics`、`CodeIndex`/`CodeGraph`、LSP 3.17 `LspPool`、`PathValidator`、`CommandRiskGuard`、`OsSandbox`、`CompletionGate`、`LintGate`、`McpTrustPolicy`、`Contracts` 以及 `BrowserBackend` / `PlaywrightBackend`。 |
| `pilot-server/` | Spring Boot 4.0.9 + SQLite WAL（`sqlite-jdbc` 3.50.3.0） | 按领域分包的控制器（`com.pilot.server.<domain>.*`）、持久化事件存储与 SSE v3（`protocol=3`、`event:heartbeat`）游标回放、JSON-RPC `/api/rpc`、ACP 执行桥接、崩溃恢复、审批协调器、Shadow Git 检查点、`ValidationLedger`、完成凭证与交接胶囊、`BrowserRuntime` 与 `EgoBrowserBackend`、`SkillService`、`ExternalPluginService`、定时任务以及诊断与备份维护。 |
| `pilot-web/` | React 19.3 + TypeScript 6 + Vite 6 + Zustand 5 + CodeMirror 6 + StyleX | Wave 4 设计系统工作台（`frontend/src/store/`、`api/`、领域 CSS）、`protocol=3` 助手消息块、生成式 UI HTML/SVG 沙箱卡片、内联 Plan 审阅批注、`plan`/`act` 模式栏、输入框技能/模式徽章、Antigravity/Codex 侧边栏状态指示器、Doro 可执行任务工作台、带 Diff 预览的审批卡、检查点回退、浏览器实时镜像与录像帧框选、通用文件预览；构建产物输出至 `pilot-web/src/main/resources/static` 并由 `pilot-server` 内嵌提供。 |
| `pilot-desktop-tauri/` | Tauri v2 + Rust | 单实例轻量原生桌面宿主、最小权限源站/IPC 安全边界（`security.rs`）、系统托盘、置顶审批悬浮窗、系统剪贴板文件桥、防休眠以及基于 JDK 25 `jlink` 的三平台自包含发行包构建。 |
| `pilot-mobile/` | Kotlin 2.2 / Gradle 8.11.1 / Jetpack Compose / iroh 1.1.0（`:transport`、`:bridge`、`:app`） | 可选 P2P / 中继加密 QUIC 移动伴侣客户端（`0.2.7-preview`），支持幂等回执核对与跨端一致的验证指纹展示。 |
| `schema/` 与 `sdk/` | OpenAPI 3.1.0、JSON Schema、TS & Python | 通过 `scripts/gen-schema.mjs` 机器生成的接口与 `SessionEvent` 契约，自动产出零外部依赖的 TypeScript（`sdk/ts/`）与 Python（`sdk/python/`）客户端。 |
| `examples/plugins/` | Node.js / Python | 面向 `ext.plugin_host@1` 的进程外 stdio JSON-RPC 插件参考实现（`hello-ts`、`hello-py`）。 |

---

## 3. 执行与验证生命周期

每一轮用户请求都会经过一条可审计、事件溯源的完整流水线，而非发后不管的单次生成：

```mermaid
sequenceDiagram
    participant User as 客户端 (Web / 桌面 / 移动端)
    participant Srv as pilot-server (SQLite WAL + SSE)
    participant Loop as AgentLoop 与 Harness
    participant Gate as CompletionGate / LintGate
    participant Env as 工作区、沙箱与浏览器

    User->>Srv: POST /api/sessions/{id}/messages (plan 或 act)
    Srv->>Srv: 持久化用户消息与 run.started (seq N)
    Srv-->>User: 推送 SSE 事件流 (单调游标)
    Loop->>Env: PreFlightLocator + 并行读/搜工具
    Loop->>Srv: 策略要求时发起审批 (ASK / 高危动作)
    Srv-->>User: approval.required (附带内联 Diff 预览)
    User->>Srv: 批准 / 拒绝 (唤醒 CompletableFuture)
    Loop->>Env: 写前快照 -> edit_file / run_command / browser_agent
    Loop->>Gate: 候选收尾检查 (计划项、验证、策略、Lint)
    alt 缺少验证或存在 Lint 错误
        Gate-->>Loop: 注入续跑提示 (有界重试)
    else 验证通过或达到有界阻塞
        Srv->>Srv: 更新 ValidationLedger 与工作区指纹
        Srv-->>User: run.completed / run.ended + 完成凭证
    end
```

---

## 4. 五项核心架构不变量

1. **事件溯源持久化与崩溃恢复**
   - 所有状态跃迁均先作为不可变 `EventEnvelope` 写入 SQLite（WAL 模式），再经 SSE v3（`protocol=3`、`assistant.block` / `assistant.block.preview`、标准 `event:heartbeat` 心跳帧）广播至客户端。
   - SSE 客户端记录已接收的最后序列游标，断线重连后按游标无漏无重补齐缺失事件。
   - 遭遇进程强杀（`SIGKILL`）并重启后，恢复协调器（`InterruptedRunRecovery`、`TaskControlRecovery`、`SubagentRecovery`、`GitWorktreesRecovery`）会在**对外接受新请求前**将遗留的 `RUNNING` / `WAITING_APPROVAL` 记录安全收尾为 `INTERRUPTED`（消除重启租约竞态），既不盲目重放副作用，也不向陈旧 PID 发送信号。详见[可靠性：持久化、重启与长稳](reliability.md)。

2. **前缀缓存友好的上下文治理（`ContextBudget`）与本地抽取式压缩**
   - 双轨 Token 与字符护栏配合四层滞回阈值（`80% / 86% / 90% / 96%`）。在 `80%` 以下保持历史严格只追加（2026 年 12 月真实遥测纯追加主轮次 KV 命中率达 **98.06%**）；延迟工具裁剪与冻结初始计划快照将首轮静态开销压降 **-51.8%**。
   - **自动本地抽取式压缩**：针对 DeepSeek Flash/V4（其他模型亦可手动选用），Pilot 直接在本地执行免密钥抽取式压缩而非调用独立摘要模型——避开 `3.81%` 压缩缓存断崖，同时在运行中途保留已激活的 `use_skill` 负载。

3. **运行时内生验证（`ValidationLedger`、`CompletionGate` 与 `InlineCodeDiagnostics`）**
   - 验证证据随工具执行与宿主机侧浏览器观测（核对动作 + 标签页 + 必需文案 + 源站修订）原生落账，并与工作区文件指纹（`WorkspaceFingerprint`）强绑定。
   - 验证通过后的任何文件改动都会自动将旧证据标为 `STALE`，撤销失效的人工验收结论。
   - `InlineCodeDiagnostics`（`6–32 ms`）、`LintGate`（支持缺失 linter 软放行）与 `pilot.policy.yaml` 以 fail-closed 方式约束收尾门禁且消除绿灯后冗余复检。详见[与验证类工具的差异](verification-approach.md)与[完成凭证、策略与任务交接](completion-capsule.md)。

4. **纵深防御的执行边界**
   - `PathValidator` 通过 `NOFOLLOW_LINKS` + `toRealPath()` 解析最近现存祖先路径，彻底拦截符号链接越界。
   - `CommandRiskGuard` 即使在 `AUTO` 模式下仍强制执行不可绕过的硬阻断（删根/家目录/工作区根/工作区外灾难性删除），并在 `AUTO_EDIT` / `ASK` 模式下拦截高危操作。
   - `OsSandbox` 在 macOS（Seatbelt，含 PTY 白名单）、Linux（bubblewrap，含 PTY 白名单）与 Windows（fail-closed 受限令牌运行器）中为 `run_command` 提供写隔离，支持全局 / 项目 / 会话三层沙箱模式（`READ_ONLY`、`WORKSPACE_WRITE`、`FULL_ACCESS`）。
   - `McpTrustPolicy` 钉住规范化启动配置的 `SHA-256` 哈希及逐工具 `toolHash`，防范静默篡改（Rug-Pull）。
   - `SecretScrubber` 在错误摘要、工具输出、日志与诊断导出全链路对令牌、主流密钥前缀、PEM 私钥块与 URL 口令执行脱敏。

5. **多引擎隔离浏览器运行时（`BrowserRuntime`）与多提供商 `ModelAdapter`**
   - `browser_agent` 在独立子代理上下文中运行，禁用工作区文件、Shell 与任意 `evaluate` 权限，支持 ARIA 树敏感字段脱敏、多标签弹窗回收、`storageState` 与网络 Mock。
   - `BrowserRuntime` 统一抽象三类后端：受管 Playwright Chromium（`builtin`）、本机回环 Chrome / Edge CDP（`cdp`）以及本机 **Ego Lite**（`ego`）——支持单轮 `/ego-browser` 定向路由（`forEgoSession()`）、子通道泳道同步与轮次结束自动释放控制权（`releaseTurnControl()`），且不修改全局浏览器引擎设置。详见[浏览器自动化与 Ego Lite](browser-automation.md)。
   - `ModelAdapter` 统一适配 **12 家提供商**（OpenAI/Codex、Anthropic、Gemini、DeepSeek、智谱/Z.ai GLM 及 Coding Plan，以及 Qwen、Kimi、OpenRouter、Groq、Mistral、MiniMax、xAI Grok），内置按端点隔离的 400/422 可选字段拒绝缓存并经协议回放验证（历史推理缺失 **58 → 0**、参数失配 **73 → 0**）。

---

## 相关文档

- [PROJECT_TECHNICAL_GUIDE.md](../../PROJECT_TECHNICAL_GUIDE.md) — 深度子系统技术导览与源码阅读路线
- [ARCHITECTURE_DECISIONS.md](../../ARCHITECTURE_DECISIONS.md) — 架构决策记录（ADR）
- [API、Schema 与 SDK](api-and-sdk.md) — REST、SSE、JSON-RPC 2.0、OpenAPI 与自动生成 SDK
- [安全与隐私](security.md) — 权限档位、沙箱、浏览器隐私与密钥脱敏
- [可靠性：持久化、重启与长稳](reliability.md) — 持久性证明与进程崩溃边界
