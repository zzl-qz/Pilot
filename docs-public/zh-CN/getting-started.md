# 首次启动指南

[English](../getting-started.md) | [简体中文](getting-started.md)

> 最后更新：2026-12-15

Pilot 默认完全运行在本机：工作区文件、SQLite 事件历史、写前快照与执行护栏均留在你的设备上。在生产代码库上使用前，建议先准备一个可丢弃的测试仓库，安全体验审批卡片、验证账本与检查点回退流程。

---

## 运行条件

| 要求 | 说明 |
| --- | --- |
| **操作系统** | 64 位 **macOS**、**Windows** 或 **Linux**。Linux 自动准备运行时目前面向 **glibc** 发行版（暂不自动准备 Alpine 等 musl 发行版）。 |
| **Git** | 用于克隆仓库，以及在工作区内启用 Git 状态、差异与检查点功能。 |
| **命令行环境** | macOS / Linux 使用 Bash；Windows 使用 PowerShell 或命令提示符。*（请勿在 Windows Git Bash 中运行 `start.sh`，请改用 `start.cmd`。）* |
| **首次启动需联网** | 首次启动会在 Pilot 私有缓存中自动准备 **Java 25**、**Node.js 22** 与 Electron 桌面端依赖，不要求本机预装 Maven。 |
| **可选：Android / 移动桥接** | 仅在构建或测试可选 Android 伴侣客户端或移动桥接组件时需要 **Java 21**、Gradle（仓库自带 Wrapper）与 Android SDK。详见 [Android 与移动连接](../../pilot-mobile/README.md)。 |
| **可选：自包含桌面发行包** | 若需构建内置精简 JRE、不依赖宿主 Java 的安装包，见[自包含发行包构建指南](../../pilot-desktop/RELEASE_PACKAGING.md)。 |

---

## 1. 克隆并启动

```sh
git clone https://github.com/zzl-qz/Pilot.git
cd Pilot
```

### macOS / Linux

```sh
bash start.sh
```

### Windows（PowerShell 或命令提示符）

```powershell
.\start.cmd
```

首次准备会下载受管工具链、编译前后端并执行启动前校验。构建失败时启动器会立即中止，绝不会拿旧构建产物冒充启动成功。

启动完成后：
- 本地服务监听 **`http://127.0.0.1:9999`**（仅本机回环地址）。
- 桌面端依赖就绪时会自动拉起 **Electron 桌面工作台**（`PILOT_DESKTOP_LAUNCH=true`）；你也可以直接在任意现代浏览器中打开 <http://localhost:9999>。

### 常用启动变体

| 目标 | macOS / Linux | Windows（PowerShell） |
| --- | --- | --- |
| 自定义端口（`9999` 被占用时） | `bash start.sh --server.port=10001` | `.\start.cmd --server.port=10001` |
| 仅准备环境并构建校验（不启动服务） | `PILOT_START_CHECK_ONLY=true bash start.sh` | `$env:PILOT_START_CHECK_ONLY="true"; .\start.cmd` |
| 仅 Web 模式（不打开 Electron 窗口） | `PILOT_DESKTOP_LAUNCH=false bash start.sh` | `$env:PILOT_DESKTOP_LAUNCH="false"; .\start.cmd` |
| 通过 CLI 打开目录（服务已运行时） | `node scripts/pilot-cli.mjs open /path/to/repo` | `node scripts/pilot-cli.mjs open C:\work\repo` |

---

## 2. 配置模型服务

你可以零密钥直接体验工作台，也可以接入云端模型或本机免密钥推理服务。

### 方式 A：Mock 模式（无需 API Key）

打开工作台 **设置 → 模型**，切换到 **Mock 模式**，即可体验会话状态、审批流与 Diff 视图。Mock 模式不会调用真实大模型，也不代表模型代码生成能力。

### 方式 B：通过环境变量或设置页配置云端模型

可在 **设置 → 模型** 中维护多组命名预设，也可在启动终端中传入环境变量（切勿将密钥写入工作区文件或提交至 Git）：

**macOS / Linux：**

```sh
PILOT_MODEL_API_KEY="替换为你的密钥" \
PILOT_MODEL_ENDPOINT="https://api.openai.com/v1/chat/completions" \
PILOT_MODEL_MODEL="gpt-4o-mini" \
PILOT_WORKSPACE="/绝对路径/到/测试仓库" \
bash start.sh
```

**Windows（PowerShell）：**

```powershell
$env:PILOT_MODEL_API_KEY = "替换为你的密钥"
$env:PILOT_MODEL_ENDPOINT = "https://api.openai.com/v1/chat/completions"
$env:PILOT_MODEL_MODEL = "gpt-4o-mini"
$env:PILOT_WORKSPACE = "C:\work\sample-project"
.\start.cmd
```

如需在本机持久化开发配置，可将覆盖项写入已被 Git 忽略的 `pilot-server/src/main/resources/application-local.yaml`（详见[配置参考](configuration.md)）。

### 方式 C：免密钥本机模型服务

将 `PILOT_MODEL_API_KEY` 留空时，Pilot 会自动省略认证请求头，原生兼容 **Ollama**、**LM Studio**、**llama.cpp** 与 **vLLM** 等本机推理服务。

Pilot 原生支持三类模型协议，并均具备 SSE 流式输出、Prompt Caching、用量统计以及按端点/模型独立配置请求时限与计价的能力：
- **OpenAI Chat Completions**（`/v1/chat/completions`）
- **OpenAI Responses**（`/v1/responses`）
- **Anthropic Messages**（`/v1/messages`）

---

## 3. 推荐首次体验流程

1. **选择可丢弃工作区**：在侧边栏新建项目并绑定一个测试仓库目录。
2. **先切至保守权限**：将默认权限档位从 `AUTO` 切换为 **`ASK`** 或 **`READ_ONLY`**，熟悉审批卡片与 Diff 预览。
3. **试跑一次只读分析**：在输入栏按 **`Shift+Tab`** 切到 `plan` 模式（或使用 `/plan` 前缀），在后端剥离全部写入与副作用工具的前提下调研代码并产出方案。
4. **执行改动并核对证据**：
   - 切回 `act` 模式，让 Pilot 完成一处小改动并运行测试。
   - 在 **变更** 面板或审批卡片中审阅逐行 Diff。
   - 打开 **成果** 面板查看 **完成凭证（Completion Bundle）** 与工作区指纹。
5. **验证检查点回退**：尝试通过 **检查点** 执行一次回退（只撤代码、只撤对话或一起撤），确认写前快照如何保护工作区文件。

![Pilot 桌面工作台收件箱视图](../images/pilot-inbox-desktop.png)

---

## 4. 本机数据与网络默认策略

- **默认仅限本机回环**：`PILOT_SECURITY_MODE=local` 与 `PILOT_SERVER_ADDRESS=127.0.0.1` 确保局域网或公网无法直接访问 Pilot。
- **本机运行时存储**：SQLite 数据库（`.pilot/pilot.db`，WAL 模式）、附件、写前快照、浏览器证据、成果与 trace 默认存放在启动目录下的 `.pilot/` 中（可通过 `PILOT_DATA_DIR` 重定向）。在 POSIX 宿主机上，`pilot.db` 与请求诊断落盘默认收紧为 `0600`（仅当前用户可读写）。
- **脱敏诊断导出**：遇到问题时，可在 **设置 → 诊断** 中直接查看实时运行环境，并一键导出标记为 `sanitized=true` 的脱敏诊断包。
- **手机配对默认关闭**：只有在侧边栏主动点击 **连接手机** 时才会启用移动桥接。开放回环以外访问前，请先阅读[安全与隐私](security.md#6-远程访问)。

---

## 相关文档

- [功能与工作台指南](user-guide.md) — 日常工作流、斜杠命令、任务队列、检查点与通用预览
- [配置参考](configuration.md) — 完整 YAML 配置项、环境变量与 `.pilot/` 目录结构
- [安全与隐私](security.md) — 权限档位、OS 命令沙箱、脱敏机制与远程访问边界
- [故障排查与 FAQ](troubleshooting.md) — 启动、模型、沙箱或端口冲突排查手册
- [源码环境自动准备](../../SOURCE_ENVIRONMENT.md) — 受管 Java 25 / Node.js 22 自动准备机制
