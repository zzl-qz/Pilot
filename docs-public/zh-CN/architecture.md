# 系统架构概览

[English](../architecture.md) | [简体中文](architecture.md)

> 最后更新：2026-12-15

Pilot 在架构上严格划分四层边界：**共享线协议与 Schema 基础库（`pilot-kit`）**、**零框架依赖的 Agent 核心引擎与契约层（`pilot-core`）**、**持久化状态机、HTTP/SSE/JSON-RPC 编排与运行时装配层（`pilot-server`）**，以及**多端人机协同界面与客户端（`pilot-web`、`pilot-desktop`、`pilot-mobile`、CLI / SDK）**。

---

## 1. 整体架构图

```mermaid
flowchart TB
    subgraph Clients["多端人机协同界面与客户端"]
        Web["React 19 / TypeScript Web 端 (pilot-web)"]
        Desktop["Electron 45 桌面壳 (pilot-desktop)"]
        Mobile["Android Compose 客户端 + iroh 1.1.0 (pilot-mobile)"]
        SDK["CLI 与生成的 TS / Python SDK (scripts / sdk)"]
    end

    subgraph Server["pilot-server (Spring Boot 4.0.9 · Java 25)"]
        API["REST API、SSE 游标流与 JSON-RPC 2.0 (/api/rpc)"]
        Session["SessionService、RunStarter 与工作流编排器"]
        Store["SQLite WAL 事件存储与写前快照"]
        Val["ValidationLedger、成果与完成凭证"]
        Approval["InMemoryApprovalBroker (Future 挂起)"]
        BrowserSvc["BrowserRuntime (Playwright / CDP / Ego Lite 桥接)"]
        SkillsSvc["SkillService 与 PluginBundleService"]
    end

    subgraph Core["pilot-core (零 Spring 依赖引擎)"]
        Loop["AgentLoop + PreFlightLocator + GoalPolicy"]
        Budget["ContextBudget (四层滞回与压缩)"]
        Gates["CompletionGate 与 LintGate"]
        Proto["ModelClient (OpenAI Chat / Responses / Anthropic SSE)"]
        Tools["ToolExecutor + PathValidator + CommandRiskGuard"]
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
| `pilot-core/` | Java 25（零 Spring） | Agent 执行循环、提示词库、25 项内置技能、四层滞回上下文预算与压缩、OpenAI / Anthropic SSE 客户端、工具契约、`CodeIndex` / `CodeGraph`、`PathValidator`、`CommandRiskGuard`、`OsSandbox`、`CompletionGate`、`LintGate`、`McpTrustPolicy`、`Contracts` 以及 `BrowserBackend` / `PlaywrightBackend`。 |
| `pilot-server/` | Spring Boot 4.0.9 + SQLite WAL（`sqlite-jdbc` 3.50.3.0） | 按领域分包的控制器（`com.pilot.server.<domain>.*`）、持久化事件存储与 SSE 游标回放、JSON-RPC `/api/rpc`、崩溃恢复、审批协调器、检查点、`ValidationLedger`、完成凭证与交接胶囊、`BrowserRuntime` 与 `EgoBrowserBackend`、`SkillService`、`ExternalPluginService`、定时任务以及诊断与备份维护。 |
| `pilot-web/` | React 19.3 + TypeScript 6 + Vite 6 + Zustand 5 + CodeMirror 6 + StyleX | 模块化工作台（`frontend/src/store/`、`api/`、领域 CSS）、`plan`/`act` 模式栏、输入框技能/模式徽章、侧边栏会话状态指示器、带 Diff 预览的审批卡、检查点回退、浏览器实时镜像与录像帧框选、通用文件预览；构建产物输出至 `pilot-web/src/main/resources/static` 并由 `pilot-server` 内嵌提供。 |
| `pilot-desktop/` | Electron 45.2.1 | 单实例桌面宿主、严格源站/IPC 安全边界（`workbench-security.mjs`）、系统托盘、置顶审批悬浮窗、防休眠、离线自动重连以及基于 JDK 25 `jlink` 的三平台自包含发行包构建。 |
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
   - 所有状态跃迁均先作为不可变 `EventEnvelope` 写入 SQLite（WAL 模式），再广播到 SSE 客户端。
   - SSE 客户端记录已接收的最后序列游标，断线重连后按游标无漏无重补齐缺失事件。
   - 遭遇进程强杀（`SIGKILL`）并重启后，恢复协调器（`InterruptedRunRecovery`、`TaskControlRecovery`、`SubagentRecovery`、`GitWorktreesRecovery`）会将遗留的 `RUNNING` / `WAITING_APPROVAL` 记录安全收尾为 `INTERRUPTED`，既不盲目重放副作用，也不向陈旧 PID 发送信号。详见[可靠性：持久化、重启与长稳](reliability.md)。

2. **前缀缓存友好的上下文治理（`ContextBudget`）**
   - 双轨 Token 与字符护栏配合四层滞回阈值（`80% / 86% / 90% / 96%`）。在 `80%` 以下保持严格只追加，尽可能维持服务商 Prompt Caching 热前缀命中。
   - 两段式摘要压缩前会先只读预演本地清理，并保留已激活的 `use_skill` 负载，避免长任务中途丢失技能指令。

3. **运行时内生验证（`ValidationLedger` 与 `CompletionGate`）**
   - 验证证据随工具执行原生落账，并与工作区文件指纹（`WorkspaceFingerprint`）强绑定。
   - 验证通过后的任何文件改动都会自动将旧证据标为 `STALE`，撤销失效的人工验收结论。
   - 工作区 `pilot.policy.yaml` 策略文件以 fail-closed 方式约束收尾门禁。详见[与验证类工具的差异](verification-approach.md)与[完成凭证、策略与任务交接](completion-capsule.md)。

4. **纵深防御的执行边界**
   - `PathValidator` 通过 `NOFOLLOW_LINKS` + `toRealPath()` 解析最近现存祖先路径，彻底拦截符号链接越界。
   - `CommandRiskGuard` 即使在 `AUTO` 模式下仍强制执行不可绕过的危险命令硬阻断与二次确认。
   - `OsSandbox` 在 macOS（Seatbelt）、Linux（bubblewrap）与 Windows（fail-closed 受限令牌运行器）中为 `run_command` 提供写隔离，支持全局 / 项目 / 会话三层沙箱模式（`READ_ONLY`、`WORKSPACE_WRITE`、`FULL_ACCESS`）。
   - `McpTrustPolicy` 钉住规范化启动配置的 `SHA-256` 哈希及逐工具 `toolHash`，防范静默篡改（Rug-Pull）。
   - `SecretScrubber` 在错误摘要、工具输出、日志与诊断导出全链路对令牌、主流密钥前缀、PEM 私钥块与 URL 口令执行脱敏。

5. **多引擎隔离浏览器运行时（`BrowserRuntime`）**
   - `browser_agent` 在独立子代理上下文中运行，禁用工作区文件、Shell 与任意 `evaluate` 权限。
   - `BrowserRuntime` 统一抽象三类后端：受管 Playwright Chromium（`builtin`）、本机回环 Chrome / Edge CDP（`cdp`）以及本机 **Ego Lite**（`ego`）——支持单轮 `/ego-browser` 定向路由（`forEgoSession()`）与轮次结束自动释放控制权（`releaseTurnControl()`），且不修改全局浏览器引擎设置。详见[浏览器自动化与 Ego Lite](browser-automation.md)。

---

## 相关文档

- [PROJECT_TECHNICAL_GUIDE.md](../../PROJECT_TECHNICAL_GUIDE.md) — 深度子系统技术导览与源码阅读路线
- [ARCHITECTURE_DECISIONS.md](../../ARCHITECTURE_DECISIONS.md) — 架构决策记录（ADR）
- [API、Schema 与 SDK](api-and-sdk.md) — REST、SSE、JSON-RPC 2.0、OpenAPI 与自动生成 SDK
- [安全与隐私](security.md) — 权限档位、沙箱、浏览器隐私与密钥脱敏
- [可靠性：持久化、重启与长稳](reliability.md) — 持久性证明与进程崩溃边界
