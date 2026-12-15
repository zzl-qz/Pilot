# 配置参考

[English](../configuration.md) | [简体中文](configuration.md)

> 最后更新：2026-12-15

Pilot 遵循标准 Spring Boot 配置优先级，本机优先的默认配置集中定义于 [`pilot-server/src/main/resources/application.yaml`](../../pilot-server/src/main/resources/application.yaml)。

---

## 1. 配置优先级与文件

服务端启动属性的生效优先级从高到低依次为：

1. **命令行参数**（例如 `--server.port=10001`、`--pilot.data.dir=/data/pilot`）
2. **JVM 系统属性**（例如 `-Dpilot.data.dir=...`、`-Dpilot.browser.ego-bin=...`）
3. **环境变量**（`PILOT_*`）
4. **Profile 专属 YAML**：`pilot-server/src/main/resources/application-local.yaml`（默认由 `PILOT_PROFILE=local` 激活，已被 Git 忽略，避免本机密钥误入版本库）
5. **基础默认配置**：`pilot-server/src/main/resources/application.yaml`

**运行时设置覆盖**：通过工作台界面或 REST API 修改的设置（如模型预设、浏览器引擎模式、命令沙箱模式、权限规则等）会持久化在 `.pilot/pilot.db` 或 `.pilot/` 下的 JSON 状态文件中，并在运行时优先于静态启动默认值。

### `application-local.yaml` 示例

```yaml
pilot:
  model:
    endpoint: https://api.openai.com/v1/chat/completions
    model: gpt-4o-mini
    api-key: sk-your-local-key-never-commit
  agent:
    workspace: /path/to/default-workspace
    permission-mode: ASK
  browser:
    allow-hosts: docs.example.com,*.github.com
```

---

## 2. 按子系统分类的环境变量速查

### 服务端、Profile 与启动器

| 环境变量 | YAML 属性 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `PILOT_SERVER_ADDRESS` | `server.address` | `127.0.0.1` | 绑定地址（默认仅回环；仅在启用 `token` 模式并配合 TLS 反向代理时设为 `0.0.0.0`） |
| *（CLI 参数）* `--server.port` | `server.port` | `9999` | HTTP / SSE 监听端口（`scripts/pilot-cli.mjs` 使用 `PILOT_PORT`） |
| `PILOT_PROFILE` | `spring.profiles.active` | `local` | 激活的 Spring Profile |
| `PILOT_DATA_DIR` | `pilot.data.dir` | `${user.dir}/.pilot` | SQLite 数据库、快照、附件、浏览器资源与 trace 的根数据目录 |
| `PILOT_ATTACHMENTS_DIR` | `pilot.attachments.dir` | `<dataDir>/attachments` | 自定义附件存储目录 |
| `PILOT_DESKTOP_LAUNCH` | `pilot.desktop.launch` | `true` | 服务启动后是否自动打开 Electron 桌面窗口 |
| `PILOT_DESKTOP_PROVISION` | `pilot.desktop.provision` | `true` | 缺失时是否自动安装 `pilot-desktop` 的 npm 依赖 |
| `PILOT_RUNTIME_PROVISION` | `pilot.runtime.provision` | `true` | 是否在 `.pilot/runtime` 自动准备私有 Python 3.12 / Node 22 供 `run_command` 使用 |
| `PILOT_RUNTIME_LAZY` | `pilot.runtime.lazy` | `true` | 延迟至首次需要时再下载私有运行时，以加快启动速度 |
| `PILOT_START_CHECK_ONLY` | *（仅启动器）* | `false` | 仅执行 `start.sh` / `start.cmd` 的环境准备与构建校验，不启动服务 |
| `PILOT_OFFLINE` | *（仅启动器）* | `false` | 在启动器脚本中强制离线模式 |

### 模型提供商与请求时限

| 环境变量 | YAML 属性 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `PILOT_MODEL_API_KEY` | `pilot.model.api-key` | 空 | 模型服务 API 密钥（留空可用于 Mock 模式或免密钥 Ollama / LM Studio / vLLM） |
| `PILOT_MODEL_ENDPOINT` | `pilot.model.endpoint` | `https://api.openai.com/v1/chat/completions` | OpenAI Chat Completions、OpenAI Responses、Anthropic Messages、Gemini 或 12 家 `ModelAdapter` 提供商（DeepSeek、智谱/Z.ai GLM 及 Coding Plan、Qwen、Kimi、OpenRouter、Groq、Mistral、MiniMax、xAI Grok）的根 URL 或完整端点地址 |
| `PILOT_MODEL_MODEL` | `pilot.model.model` | `gpt-4o-mini` | 默认模型标识 |
| `PILOT_MODEL_PROTOCOL` | `pilot.model.protocol` | 自动识别 | 可选显式指定线协议 |
| `PILOT_MODEL_TIMEOUT_SECONDS` | `pilot.model.timeout-seconds` | `900` | 单次请求总超时秒数（涵盖响应头与完整响应体，可在 UI 按模型单独覆盖） |
| `PILOT_MODEL_IDLE_TIMEOUT_SECONDS` | `pilot.model.idle-timeout-seconds` | `150` | 流式无数据等待超时秒数（`0` 表示跟随总超时） |
| `PILOT_MODEL_CONNECT_TIMEOUT_SECONDS` | `pilot.model.connect-timeout-seconds` | `10` | 对话与模型列表共用的 TCP/TLS 建连超时秒数 |
| `PILOT_VOICE_MODEL` | *（语音）* | 空 | 兼容 OpenAI 协议或本机 Whisper 端点的默认语音转写模型 |
| `PILOT_VOICE_MAX_RECORDING_SECONDS` | *（语音）* | `120` | 单次语音录制最大时长（秒） |

**内置响应体积上限**：普通 JSON 响应体 `32 MiB`、SSE 流累计 `64 MiB`、单条 SSE 行 `1,048,576` 字符、错误响应体 `64 KiB`、模型列表与搜索响应 `4 MiB`、`web_fetch` 正文 `2 MiB`。

### Agent 循环、工作流与预算护栏

| 环境变量 | YAML 属性 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `PILOT_WORKSPACE` | `pilot.agent.workspace` | `${user.dir}` | 文件与命令工具默认可访问的工作区根目录 |
| `PILOT_PERMISSION_MODE` | `pilot.agent.permission-mode` | `AUTO` | 工具权限档位：`READ_ONLY`、`ASK`、`AUTO_EDIT` 或 `AUTO` |
| `PILOT_AGENT_GOAL_MODE_ENABLED` | `pilot.agent.goal-mode-enabled` | `true` | 是否启用 `/goal` 自主目标编排模式 |
| `PILOT_AGENT_COMPLETION_CHECKS` | `pilot.agent.completion-checks` | `true` *（`application.yaml`）* | 编码轮次收尾前是否要求改动后的验证检查 |
| `PILOT_AGENT_LINT_GATE_ENABLED` | `pilot.agent.lint-gate-enabled` | `false` | 收尾时是否执行仓库级 Lint 门禁 |
| `PILOT_AGENT_LINT_ON_FAILURE` | `pilot.agent.lint-on-failure` | `retry` | Lint 失败策略：`retry`、`pass` 或 `stop` |
| `PILOT_AGENT_REPOSITORY_BRIEF` | `pilot.agent.repository-brief` | `full` *（`application.yaml`）* | 初始仓库摘要级别：`full`、`brief` 或 `off` |
| `PILOT_AGENT_MAX_STEPS` | `pilot.agent.max-steps` | `1000` | 单段运行的最大步数熔断上限 |
| `PILOT_AGENT_DIRECT_MAX_REQUESTS` | `pilot.agent.direct-max-requests` | `500` | 普通轮次单段运行的最大模型请求收敛上限 |
| `PILOT_AGENT_CONTEXT_MAX_CHARS` | `pilot.agent.context-max-chars` | `400000` | 按字符估算的上下文预算上限（范围 `20000`–`2000000`） |
| `PILOT_AGENT_REPEAT_REMIND_AT` | `pilot.agent.repeat-remind-at` | `3` | 连续无进展重复工具调用触发提醒阈值（`0` 关闭，须小于 `repeat-abort-at`，默认 `5`） |
| `PILOT_AGENT_APPROVAL_TIMEOUT_SECONDS` | `pilot.agent.approval-timeout-seconds` | `300` | 审批请求无人响应后自动按拒绝超时的秒数 |
| `PILOT_AGENT_RUN_THREADS` | `pilot.agent.run-threads` | `4` | 并发执行运行线程数（`1`–`16`） |
| `PILOT_AGENT_DIRECT_MAX_INPUT_TOKENS` / `_OUTPUT_TOKENS` / `_ACTIVE_MILLIS` | `pilot.agent.direct-max-*` | `50M` / `2M` / `8h` | 普通运行的高水位异常熔断阈值 |
| `PILOT_AGENT_GOAL_MAX_INPUT_TOKENS` / `_OUTPUT_TOKENS` / `_ACTIVE_MILLIS` | `pilot.agent.goal-max-*` | `50M` / `2M` / `8h` | `/goal` 运行的高水位异常熔断阈值 |
| `PILOT_WORKFLOW_ENABLED` | `pilot.workflow.enabled` | `true` | 是否启用结构化编码工作流与独立验证环节 |
| `PILOT_WORKFLOW_PLAN_APPROVAL_BEFORE_EDIT` | `pilot.workflow.plan-approval-before-edit` | `false` | 每次改代码前是否强制要求显式批准计划 |
| `PILOT_WORKFLOW_MAX_VERIFY_RETRIES` | `pilot.workflow.max-verify-retries` | `3` | 自动验证最大重试轮次 |
| `PILOT_WORKFLOW_SAME_FAILURE_LIMIT` | `pilot.workflow.same-failure-limit` | `2` | 相同验证失败连续出现 N 次后停止重试 |

### 执行沙箱与容器隔离

| 环境变量 | YAML 属性 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `PILOT_EXECUTION_ISOLATION` | `pilot.execution.isolation` | `local` | 校验命令隔离方式：`local`（OS 沙箱）或 `container`（Docker / Podman，不可用时显式报错不静默降级） |
| `PILOT_CONTAINER_RUNTIME` | `pilot.execution.runtime` | 自动检测 | 显式指定容器运行时二进制（`docker` 或 `podman`） |
| `PILOT_EXECUTION_NETWORK` | `pilot.execution.network` | `false` | 容器验证构建期间是否允许出网 |
| `PILOT_EXECUTION_COMMAND_NETWORK` | `pilot.execution.command-network` | `true` | macOS Seatbelt / Linux bubblewrap 沙箱内 `run_command` 是否允许出网 |
| `PILOT_WINDOWS_SANDBOX_RUNNER` | *（沙箱）* | `<dataDir>/bin/pilot-sandbox.exe` | 覆盖 Windows 受限令牌沙箱运行器路径 |
| `PILOT_SANDBOX_ENABLED` / `PILOT_SANDBOX_STRICT` | *（沙箱）* | `true` / `false` | 启停 OS 沙箱，或强制严格 fail-closed 探测 |

### 浏览器自动化与 Ego Lite

| 环境变量 | YAML 属性 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `PILOT_BROWSER_LAZY` | `pilot.browser.lazy` | `true` | 延迟至首次打开浏览器面板或发起 `/browser` 任务时再下载/启动 Chromium |
| `PILOT_BROWSER_HEADLESS` | `pilot.browser.headless` | `true` | 在浏览器面板中以无头模式运行内置 Chromium（设为 `false` 且有桌面环境时弹出系统窗口） |
| `PILOT_BROWSER_ALLOW_HOSTS` | `pilot.browser.allow-hosts` | 空 | 逗号或空白分隔的放行主机清单（支持 `*.example.com` 通配子域）；外部 CDP 目标必填 |
| `PILOT_BROWSER_DENY_HOSTS` | `pilot.browser.deny-hosts` | 空 | 拒绝访问主机清单（始终优先于 `allow-hosts`） |
| `PILOT_BROWSER_SENSITIVE_HOSTS` | `pilot.browser.sensitive-hosts` | 空 | 需执行 DOM 与帧遮挡的额外敏感认证域名 |
| `PILOT_BROWSER_SENSITIVE_ALLOW_HOSTS` | `pilot.browser.sensitive-allow-hosts` | 空 | 敏感认证遮挡的例外放行清单（绝不覆盖支付页硬拦截） |
| `PILOT_BROWSER_MAX_DOWNLOAD_BYTES` | `pilot.browser.max-download-bytes` | `0`（`50 MiB`） | 浏览器单文件下载字节上限（`0` 沿用默认 `50 MiB`） |
| `PILOT_BROWSER_CDP` | `pilot.browser.cdp-endpoint` | 空 | 本机回环 Chrome / Edge 调试端口地址（如 `http://127.0.0.1:9222`） |
| `PILOT_BROWSER_PERSISTENT_PROFILE` | `pilot.browser.persistent-profile` | `false` | 重启后是否保留内置 Chromium 登录态配置目录 |
| `PILOT_BROWSER_HOME` | `pilot.browser.home` | `<dataDir>/browser` | 覆盖 Playwright Sidecar 与内置浏览器存放目录 |
| `PILOT_BROWSER_PREFER_BUNDLED` | `pilot.browser.prefer-bundled` | `true` | 优先使用 Pilot 受管 Chromium 而非系统 Chrome / Edge |
| `PILOT_EGO_BIN` | `-Dpilot.browser.ego-bin` | 自动发现 | 显式指定本机 `ego-browser` 可执行文件路径，用于 Ego Lite 集成 |

### 联网搜索、技能、安全、移动端与数据保留

| 环境变量 | YAML 属性 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `PILOT_WEB_SEARCH_PROVIDER` | `pilot.web-search.provider` | `auto` | `auto`、`bocha`、`tavily`、`brave`、`serper`、`exa`、`searxng` 或 `public` |
| `PILOT_WEB_SEARCH_API_KEY` | `pilot.web-search.api-key` | 空 | 通用搜索密钥（也支持按源分项配置 `PILOT_WEB_SEARCH_{BOCHA,TAVILY,BRAVE,SERPER,EXA}_API_KEY`） |
| `PILOT_WEB_SEARCH_FALLBACK_ENABLED` | `pilot.web-search.fallback-enabled` | `true` | 主搜索源失败时是否自动回退到本机 SearXNG 与免密钥公开只读 API |
| `PILOT_WEB_SEARCH_PROXY` | `pilot.web-search.proxy` | 空 | 云端搜索与受管 SearXNG 的出网 HTTP(S) 代理（回环地址始终直连） |
| `PILOT_WEB_SEARCH_LOCAL` / `_LAZY` | `pilot.web-search.local` / `.lazy` | `true` / `true` | 托管本机 SearXNG 实例，并延迟至首次搜索时启动 |
| `PILOT_SKILLS_DIR` | `pilot.skills.user-dir` | `<dataDir>/skills` | 用户级个人技能目录 |
| `PILOT_SKILLS_DISCOVER_USER_COMPAT` | `pilot.skills.discover-user-compat` | `true` | 额外扫描 `~/.agents/skills`、`~/.agent/skills`、`~/.claude/skills` 与 `~/.cursor/skills` |
| `PILOT_SECURITY_MODE` | `pilot.security.mode` | `local` | `local`（仅本机回环）或 `token`（需要共享访问令牌） |
| `PILOT_SECURITY_TOKEN` | `pilot.security.token` | 空 | `mode=token` 时生效的共享访问令牌 |
| `PILOT_SECURITY_ALLOWED_ORIGINS` | `pilot.security.allowed-origins` | 空 | 远程反向代理场景下显式放行的 CORS / `Origin` 清单 |
| `PILOT_SECURITY_ALLOWED_HOSTS` | `pilot.security.allowed-hosts` | 仅回环 | 自定义代理域名的 `Host` 请求头放行清单（含端口） |
| `PILOT_SECURITY_RATE_LIMIT` | `pilot.security.rate-limit-per-minute` | `600` | 每分钟 API 限流配额 |
| `PILOT_SECURITY_AUDIT` | `pilot.security.audit` | `true` | 是否向 `.pilot/audit/` 写入访问审计日志 |
| `PILOT_MOBILE_MODE` | `pilot.mobile.mode` | `auto` | `auto`（P2P 直连 + 公共 iroh 中继兜底）或 `direct`（禁用公共发现与中继） |
| `PILOT_MOBILE_RELAY` | `pilot.mobile.relay` | 空 | 自定义 iroh 中继地址（例如 `https://relay.example.com:443`） |
| `PILOT_RETENTION_DAYS` | `pilot.retention.days` | `0`（永久保留） | 旧事件、快照与 trace 的每日清理阈值天数（不会删除会话记录本身） |
| `PILOT_RETENTION_SNAPSHOTS_MAX_MB` | `pilot.retention.snapshots-max-mb` | `1024` | `.pilot/snapshots` 磁盘预算（超限时优先回收最早的已完成运行；`0` 表示禁用） |
| `PILOT_RETENTION_BACKUPS_DAYS` / `_VALIDATION_DAYS` / `_ATTACHMENTS_DAYS` | `pilot.retention.*-days` | `0` | 备份、验证证据与孤立附件的独立保留天数 |
| `PILOT_DEBUG_DUMP_MODEL_REQUESTS` | `pilot.debug.dump-model-requests` | `false` | 将脱敏后的模型请求体落盘到 `.pilot/debug-requests/`（POSIX 下权限 `0600`） |

---

## 3. 数据目录（`.pilot/`）结构说明

默认情况下，Pilot 将全部运行态数据存放在 `${user.dir}/.pilot`（已被 Git 忽略）。通过 `PILOT_DATA_DIR` 可将整棵目录干净迁移到其他路径。

```text
.pilot/
├── pilot.db                  # SQLite 事件存储、会话、项目与设置（WAL 模式，POSIX 权限 0600）
├── pilot.db-wal / -shm       # SQLite WAL 日志与共享内存文件
├── attachments/              # 上传的消息附件（受 AttachmentLimits 上限约束）
├── audit/                    # 安全访问审计日志
├── backups/                  # 通过工作台或维护 CLI 创建并校验的备份包
├── browser/                  # 受管 Playwright Sidecar、Chromium 二进制与持久化配置目录
├── browser-evidence/         # 页面截图、DOM 抓取与 .replay.json 过程录像
├── commands/                 # 后台命令任务元数据与日志
├── debug-requests/           # 脱敏模型请求落盘（仅在 dump-model-requests=true 时生成）
├── mobile/                   # 宿主机加密身份与已授权 Android 设备记录
├── repository-briefs/        # 按仓库指纹缓存的仓库摘要快照
├── runtime/                  # 自动准备的私有 Python / Node 工具链（启用时）
├── searxng/                  # 本机受管 SearXNG 运行时（懒启动时生成）
├── skills/                   # 用户级个人技能目录（可用 PILOT_SKILLS_DIR 覆盖）
├── skills-prefs.json         # 置顶、取消置顶与禁用技能偏好
├── snapshots/                # 支撑时间旅行检查点的写前文件快照
├── tasks/                    # 任务控制契约与验收条件状态
├── tmp/                      # 作用域隔离的临时目录
├── traces/                   # 按会话落盘的 JSONL 执行轨迹
├── validation/               # ValidationLedger 验证证据记录
├── work-products/            # 生成的成果交付物（报告、Office 文件、完成凭证等）
├── workflows/                # 保存的工作流与流水线定义
└── worktrees/                # 多智能体运行使用的隔离 Git worktree 检出目录
```

> **提示**：工作区级放行规则（例如已批准的按站点生效的浏览器 `evaluate` 权限）保存在 `~/.pilot/workspace-allow.json`；数据目录同级的 `.pilot-maintenance/` 则用于存放跨进程备份/恢复锁与回滚日志。

---

## 4. 附件与多部分上传上限

- **消息附件（`pilot.attachments.*`）**：默认单文件上限 **32 MiB**、单条消息总计上限 **64 MiB**（由 `AttachmentLimits` 统一约束）。移动端客户端会自动派生更严格的上限（**最多 16 个文件**、**单文件 2 MiB**、**总计 6 MiB**）。
- **语音多部分上传（`spring.servlet.multipart.*`）**：默认 `max-file-size: 10MB`、`max-request-size: 11MB`。

---

## 相关文档

- [首次启动指南](getting-started.md) — 首次启动与模型快速接入
- [部署与运维指南](deployment-and-operations.md) — 自托管运维、CLI 守护进程、备份与离线恢复
- [安全与隐私](security.md) — `AUTO` 档位、沙箱、浏览器放行清单与 `token` 模式的安全边界
- [技能、规则与斜杠命令](skills-and-rules.md) — 技能目录与 `PILOT_SKILLS_DISCOVER_USER_COMPAT`
- [浏览器自动化与 Ego Lite](browser-automation.md) — 浏览器引擎模式、CDP 与 `PILOT_EGO_BIN`
