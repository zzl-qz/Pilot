# Pilot 新人接手地图（ONBOARDING）

> 目标：帮助新接手同事在 **15 分钟内**看清仓库分层、主链路源码位置、改动入口与验证命令，不需要翻遍历史文档。

---

## 1. 仓库真源分工（先看什么，不用看什么）

| 文档 | 定位 | 何时阅读 |
| :--- | :--- | :--- |
| **[ONBOARDING.md](ONBOARDING.md)**（本文） | 当前模块地图、调用主线、排障与黄金验证命令 | 接手第一天必看 |
| [README.zh-CN.md](README.zh-CN.md) / [README.md](README.md) | 产品定位、首次启动与能力概览 | 了解外部形态 |
| [docs-public/zh-CN/README.md](docs-public/zh-CN/README.md) | 公开文档总索引（25 篇双语文档） | 查找对外功能/配置/安全文档 |
| [docs-public/zh-CN/architecture.md](docs-public/zh-CN/architecture.md) | 系统架构、SSE 游标恢复、安全沙箱边界 | 理解运行时不变量 |
| [ARCHITECTURE_DECISIONS.md](ARCHITECTURE_DECISIONS.md) | 关键架构取舍（含包依赖无环棘轮 `PackageDependencyTest`） | 拆模块/建新包前必看 |
| [CONTRIBUTING.md](CONTRIBUTING.md) | 配置维护入口、协议约定、本地验证与提交流程 | 提交 PR 前必看 |
| [CODE_STANDARDS.md](CODE_STANDARDS.md) | 增量编码红线与自动化检查边界 | 写生产代码前必看 |
| [PROJECT_TECHNICAL_GUIDE.md](PROJECT_TECHNICAL_GUIDE.md) | 子系统深度导览与故障排查表 | 深入具体子系统时查阅 |
| [SOURCE_ENVIRONMENT.md](SOURCE_ENVIRONMENT.md) | 源码启动环境自动准备（JDK 25 / Node 22 / 缓存与离线开关） | 排查启动与环境问题时查阅 |
| [CHANGELOG.md](CHANGELOG.md) | 按真实提交记录整理的阶段演进 | 快速了解近期重大变化 |
| [docs-public/archive/README.md](docs-public/archive/README.md) | 历史阶段规划与早期方案（**非当前实现真源**） | 仅追溯历史背景 |

---

## 2. 模块边界与依赖方向

```text
pilot-web (React 19 + TS 6 + Zustand) / pilot-desktop (Electron 45) / pilot-mobile (Android)
        │  REST + JSON-RPC + SSE (protocol=2)
        ▼
pilot-server (Spring Boot 4.0.9 · SQLite WAL · 会话/运行调度 · 权限/恢复 · 验证账本)
        │
        ▼
pilot-core   (纯 Java 25，零 Spring 依赖 · AgentLoop · 工具集 · 沙箱 · 压缩 · 25 个内置技能)
        │
        ▼
pilot-kit    (最小公共底座 · Wire 协议适配 · SchemaGen · 插件宿主 · Checks/Copies 等工具)
```

各模块均有独立说明文档：
- 后端与核心：[pilot-kit/README.md](pilot-kit/README.md) · [pilot-core/README.md](pilot-core/README.md) · [pilot-native/README.md](pilot-native/README.md) · [pilot-server/README.md](pilot-server/README.md)
- 多端客户端：[pilot-web/README.md](pilot-web/README.md) · [pilot-desktop-tauri/README.md](pilot-desktop-tauri/README.md)（含 [package-desktop-release.mjs](scripts/package-desktop-release.mjs)）· [pilot-mobile/README.md](pilot-mobile/README.md)
- 扩展与集成：[sdk/README.md](sdk/README.md) · [examples/README.md](examples/README.md)

**硬约束**：
- Maven 4 模块（`pilot-kit`、`pilot-core`、`pilot-server`、`pilot-web`）依赖严格单向向下：`pilot-server → pilot-core → pilot-kit`，严禁反向依赖；
- Java 源码包必须有 `package-info.java` 且包级依赖无环，由 `PackageDependencyTest` 在编译测试期强制守门；
- 服务端 REST 控制器按领域组织在 `com.pilot.server.<domain>.*` 下（没有集中式 `controller` 包）。

---

## 3. 一条用户消息的完整调用主线（第一遍只读这 6 个点）

1. **前端输入与状态**：`pilot-web/frontend/src/store.ts`（组合根）与 `src/store/`（领域协调切片，`input.ts`、`sessions.ts`、`streams.ts` 等）配合 `src/api/` 发起带回执的消息请求，事件流归约在 `pilot-web/frontend/src/thread-reducer.ts`。
2. **HTTP / SSE 入口**：`pilot-server/src/main/java/com/pilot/server/session/SessionController.java`（发消息、排队、转向）与 `pilot-server/src/main/java/com/pilot/server/session/history/SessionHistoryController.java`（SSE `protocol=2` 实时流与历史游标回放）。
3. **运行编排与恢复**：`pilot-server/src/main/java/com/pilot/server/agent/AgentRunService.java` 与 `AgentRunPreparation.java` 负责装配历史、工具、模型、权限、浏览器路由（含 `/ego-browser`）、检查点与断连重试，并在后台线程驱动循环。
4. **核心 Agent 循环**：`pilot-core/src/main/java/com/pilot/core/loop/AgentLoop.java`（决策循环）配合 `ToolTurn`、`ToolExecutor`、`RunFinisher`、`ContextCompactor` 推进每一轮模型调用与工具执行。
5. **具体工具与沙箱**：文件编辑参考 `pilot-core/src/main/java/com/pilot/core/tool/file/EditFileTool.java`（路径校验 → 快照 → 写入），命令执行参考 `pilot-core/src/main/java/com/pilot/core/tool/command/RunCommandTool.java` 与 `pilot-core/src/main/java/com/pilot/core/exec/OsSandbox.java`（三档沙箱模式）。
6. **内置技能与外部发现**：25 个内置技能位于 `pilot-core/src/main/resources/skills/`（`index.txt` 登记，含 `ego-browser`、`human-craft`、`swarm` 等），由 `SkillCatalog` + `SkillService` 按三层渐进式披露加载，并默认兼容发现用户外部技能目录（`pilot.skills.discover-user-compat=true`）；详见 [docs-public/zh-CN/skills-and-rules.md](docs-public/zh-CN/skills-and-rules.md)。

---

## 4. “我想改 X，应该去哪改？”速查表

| 需求场景 | 核心入口文件 | 必同步检查项 |
| :--- | :--- | :--- |
| **新增或修改工具** | `pilot-core/src/main/java/com/pilot/core/tool/` + `WorkspaceToolFactory.java` | 工具权限属性、`ToolNames`、参数校验、对应单测 |
| **新增或调整内置技能** | `pilot-core/src/main/resources/skills/<slug>/SKILL.md` + `index.txt` | `SkillCatalogTest`、`description` 简洁清晰、快捷命令不冲突 |
| **调整浏览器 / Ego Lite 路由** | `BrowserMode.java`、`BrowserRuntime.java`、`EgoBrowserBackend.java`、`pilot-web/frontend/src/lib/commands.ts` | `BrowserModeTest`、`EgoBrowserBackendTest`、前端 `commands`/`skills` 单测 |
| **修改后端 API / DTO / 事件** | `pilot-server/src/main/java/com/pilot/server/<domain>/*Controller.java` | 运行 `node scripts/gen-schema.mjs` 同步 TS 类型、OpenAPI 与 TS/Python SDK，并用 `--check` 校验 |
| **修改前端页面 / 状态 / 样式** | `pilot-web/frontend/src/components/` + `src/store/` + `src/api/` + `src/styles/` | `npm --prefix pilot-web/frontend run check` 与 `test:unit` |
| **调整上下文压缩 / 提示词** | `ContextCompactor.java`、`pilot-core/src/main/resources/prompts/` | `PromptLibraryTest`、`PromptPrefixByteStabilityTest` |
| **修改模型协议适配** | `pilot-kit/src/main/java/com/pilot/kit/provider/` + `WireModelClient.java` | OpenAI Chat / Responses / Anthropic / Gemini 流式与缓存兼容 |
| **调整沙箱 / 安全边界** | `OsSandbox.java`、`PathValidator.java`、`CommandRiskGuard.java` | macOS / Linux / Windows 三平台分支与越界单测 |

---

## 5. 本地开发与黄金验证命令（三平台通用）

> Java 25 与 Node 22 环境可由 `bash start.sh`（macOS/Linux）或 `.\start.cmd`（Windows）自动准备到私有缓存（详见 [SOURCE_ENVIRONMENT.md](SOURCE_ENVIRONMENT.md)）。

| 场景 | 命令（根目录执行） |
| :--- | :--- |
| **快速日常自检（推荐）** | `node scripts/dev-verify.mjs --quick` |
| **本地全量验证** | `node scripts/dev-verify.mjs --all` |
| **仅后端完整 Maven 验证** | `node scripts/dev-verify.mjs --backend`（或 `sh mvnw -B -ntp verify` / `.\mvnw.cmd -B -ntp verify`） |
| **仅前端类型检查 + 单元测试** | `node scripts/dev-verify.mjs --frontend`（或 `npm --prefix pilot-web/frontend run check && npm --prefix pilot-web/frontend run test:unit`） |
| **仅桌面端单元测试** | `node scripts/dev-verify.mjs --desktop`（或 `npm --prefix pilot-desktop test`） |
| **文档链接与质量规则同步** | `node scripts/dev-verify.mjs --docs`（即 `check-doc-links.mjs` + `quality-sync.mjs`） |
| **单源 Schema 与 SDK 同步校验** | `node scripts/gen-schema.mjs --check` |
| **变更行质量门禁（对齐 CI）** | `node scripts/quality-gate.mjs --base HEAD~1` |
| **Clean Code 增量文件校验** | `node scripts/clean-code-check.mjs <file...>` |
| **Java 代码自动格式化** | `sh mvnw -pl pilot-kit,pilot-core,pilot-server spotless:apply` |

---

## 6. 提交与协作约定

- **分支约定**：远端仅保留 `master`、`dev`、`S01`，不推送临时远程分支（详见 [AGENTS.md](AGENTS.md)）。
- **原子提交**：按功能点拆分提交，提交标题和正文使用中文，代码标识符与文件路径保留原文。
- **存量与增量区分**：仓库存在历史演进形成的大文件，改动时遵守 [CODE_STANDARDS.md](CODE_STANDARDS.md) 的增量红线，不顺手修改无关文件，也不把无关格式化混入业务提交。
- **社区与支持**：请遵守 [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)；排障与问题反馈参见 [SUPPORT.md](SUPPORT.md)，安全漏洞请按 [SECURITY.md](SECURITY.md) 私下上报。
