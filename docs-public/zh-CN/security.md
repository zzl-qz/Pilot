# 安全与隐私

[English](../security.md) | [简体中文](security.md)

> 最后更新：2026-12-15

Pilot 会读取你选定的工作区内容、向已配置的模型端点发送提示词与相关代码片段，并可能在本机执行文件改动、Shell 命令与受控浏览器操作。它面向**受监督的本机软件工程开发与验证**，不是多租户虚拟机沙箱、备份软件替代品或面向公网的多用户 SaaS。

---

## 1. 推荐的首次安全试用习惯

1. 先在可丢弃的 Git 测试仓库配合独立数据目录（`PILOT_DATA_DIR`）中试用。
2. 首次执行真实任务前，将权限档位从默认 `AUTO` 切为 **`ASK`** 或 **`READ_ONLY`**（或在输入栏按 `Shift+Tab` 切到只读 `plan` 模式）。
3. 审批时仔细核对每张审批卡的目标路径、内联 Diff 预览与完整命令串；拿不准时果断拒绝并可附原因说明。
4. 始终将 API 密钥放在环境变量或已被 Git 忽略的 `application-local.yaml` 中，切勿写入工作区文件。
5. 调用外部云端模型前，确认工作区不包含不得外传的凭据、隐私或受管制数据。

---

## 2. 工具权限与本机执行

### 四档权限模式

| 档位 | 行为说明 |
| --- | --- |
| `AUTO` *（默认）* | 与 Full Access 执行体验对齐：常规工作区编辑、文件写入与普通命令（含常规 `git push` 与工具调用）自动执行，**但 `CommandRiskGuard` 硬红线依然不可绕过地强制阻断**，且当前激活的 OS 命令沙箱边界照常生效。 |
| `AUTO_EDIT` | 工作区文件编辑与本机回环浏览器基础交互自动放行；Shell 命令与外网高风险操作仍需人工审批。 |
| `ASK` | 仅只读工具自动放行；文件写入、浏览器交互与 Shell 命令均需逐次审批。 |
| `READ_ONLY` | 仅允许只读工具运行；文件写入、浏览器交互与命令一律拒绝。*（此前已被明确信任的 MCP 服务器仍可启动，详见[MCP 信任模型](design-mcp-trust.md)。）* |

消息级的 **`plan` 模式**、**`/review`** 与 **`/grill-me`** 会在工具装配阶段直接剥离所有写入与副作用工具（含延迟工具），并强制加装 `READ_ONLY` 权限门。

### 高危命令红线（`CommandRiskGuard`）
即使处于 `AUTO` 档位或已配置宽泛的工作区放行规则，`CommandRiskGuard` 仍强制执行：
- **硬阻断（不可绕过）**：跨平台拦截删除根目录 `/`、用户家目录、系统盘、工作区根目录以及工作区外路径的命令——包括经 `sh -c`、`bash -c`、`cmd /c`、`powershell -Command` 等嵌套壳包装的命令。
- **在交互档位（`AUTO_EDIT` / `ASK`）拦截高危动作**：对强推或删除受保护远端分支（`main`、`master`、`dev`、`develop`、`prod`、`release/*`），以及单段命令或管道中疑似泄露凭证（`.env`、`.ssh`、私钥或密钥环境变量）的命令强制弹窗确认。

### 操作系统级命令沙箱（`OsSandbox`）
主会话的 `run_command` 在平台沙箱中运行，并提供三档可切换的**沙箱模式**，按 **会话 > 项目 > 全局**（`SESSION > PROJECT > GLOBAL`）三层优先级生效：

| 沙箱模式 | 行为说明 |
| --- | --- |
| `READ_ONLY` | 命令仅可读取；工作区与构建缓存均不可写，仅本次运行的私有临时目录可写。 |
| `WORKSPACE_WRITE` *（默认）* | 当前工作区、项目关联目录、构建缓存与私有临时目录可写；其他位置一律禁止写入。 |
| `FULL_ACCESS` | 显式关闭 OS 沙箱，命令直接在本机宿主执行（工具结果中会明确标注）。 |

各平台实现机制：
- **macOS（Seatbelt）与 Linux（bubblewrap）**：默认拒绝工作区/关联目录/构建缓存之外的一切写入，并对 PTY 设备实施显式白名单放行（`d4e844a2`），确保交互式终端命令在沙箱内顺畅运行；将 `.git/config`、`.git/hooks`、`.git/info` 锁定为只读；设置 `PILOT_EXECUTION_COMMAND_NETWORK=false` 可同时阻断命令出网。
- **Windows（受限令牌 + Low 完整性标签）**：采用 fail-closed 受限令牌运行器（`pilot-sandbox.exe`）限制文件写入（`enforcement: "partial"`）。当运行器缺失、自检失败或 ACL 授权失败时，命令**直接拒绝执行**（退出码 `127`），绝不静默降级为无沙箱裸跑。详见[Windows 命令沙箱](windows-sandbox.md)。
- **可选容器隔离**：设置 `PILOT_EXECUTION_ISOLATION=container` 后，验证命令在 Docker / Podman 容器中执行（默认 `PILOT_EXECUTION_NETWORK=false`）。容器运行时不可用时绝不静默降级，并在 `/api/maintenance/status` 明确回报原因。

### 路径校验与检查点边界
- `PathValidator` 通过 `NOFOLLOW_LINKS` + `toRealPath()` 解析最近现存祖先路径，拦截符号链接越界与悬空链接。
- 检查点（由 Shadow Git 崩溃安全快照支撑）仅保护经由 Pilot 文件工具（`edit_file`、`write_file`、`create_file`、`delete_file`、`move_file`、`apply_patch`）产生的改动。Shell 命令或外部进程带来的副作用无法自动回滚，请务必配合 Git 提交与独立备份保护重要数据。

---

## 3. 浏览器隐私与安全边界

- **源站与端口隔离**：内置 Playwright Chromium 默认仅操作本机回环地址，并对 `localhost`、`127.0.0.1`、`[::1]` 按端口精确隔离，拦截同机跨端口与未授权跨源重定向并记录 `blockedOrigins`。
- **主机放行与拒绝策略**：外部站点受 `PILOT_BROWSER_ALLOW_HOSTS` 与 `PILOT_BROWSER_DENY_HOSTS` 约束（`deny` 始终优先）。外部 Chrome CDP（`cdp`）未显式列入 `allow-hosts` 时一律不碰任何目标。
- **Ego Lite（`ego` / `/ego-browser`）安全护栏**：通过 stdin 传递结构化 JSON 负载（零 Shell 字符串拼接），沿用相同的 `allow-hosts`/`deny-hosts` 策略，硬拦截破坏性 CDP 方法（`Network.clearBrowserCookies`、`Network.clearBrowserCache`、`Browser.close`、`Browser.crash`、`Browser.crashGpuProcess`），并同样强制执行敏感页人工交接。
- **敏感页遮挡与支付硬拦截**：登录 / MFA 与支付 / 结账页面会对模型屏蔽页面文本与元素元数据，并在截图和 `.replay.json` 录像中整页遮挡或跳过敏感帧；支付与结账页面的自动化交互在工具层硬拦截并强制通过 `handoff` 移交用户亲自操作。
- **子代理隔离与 Take Control**：`browser_agent` 仅暴露去除 `evaluate` 的浏览器动作，彻底隔离文件系统与 Shell；点击 **停止控制（Take Control / Stop）** 可在毫秒级抢占中止自动化并锁定后续指令，直至用户主动恢复。
- **页面内 `evaluate` 审批**：始终要求审批；可选的站点级放行规则（`browser(evaluate:https://host)`，存于 `~/.pilot/workspace-allow.json`）严格限定动作范围，可随时在设置中撤销，绝不会放开上传、下载或敏感页。
- **上传与下载双段审查**：文件上传限定在工作区白名单内（最多 10 个文件、单文件 ≤ 25 MiB、总计 ≤ 50 MiB）并高亮 `.env`/私钥等敏感文件名；文件下载经过两阶段检查，拦截 39 种危险扩展名、高危 MIME、可执行文件魔数（`MZ`、`ELF`、`Mach-O`、`#!`、`.lnk`）与体积上限（`PILOT_BROWSER_MAX_DOWNLOAD_BYTES`，默认 50 MiB），触发阻断即取消并删除文件。

---

## 4. 桌面端与移动端边界

- **Electron 桌面端（`pilot-desktop`）**：所有 IPC 通道统一经 `workbench-security.mjs` 校验，同时核验发送窗口、主帧与精确 Chromium 源站；子 iframe 与外部/离线页面绝不会暴露 `pilotDesktop` 接口。跨源链接在独立浏览器视图打开，不替换主工作台。
- **Android 客户端（`pilot-mobile`）**：基于 iroh 1.1.0 加密 QUIC 通道，采用 5 分钟一次性配对码与绑定设备 Android Keystore 的凭据加密；移动端路由白名单绝不暴露修改设置、配对管理、任意代理或模型 API Key。

---

## 5. 模型端点、脱敏与数据保留

- **外部模型数据流**：真实运行会把提示词、相关工作区片段和工具结果发送到你配置的模型端点。Pilot 运行在本机并**不会**让云端 API 自动变成离线本地计算；如需严格离线，请连接本机模型服务（Ollama、LM Studio、llama.cpp、vLLM）。
- **全链路脱敏（`SecretScrubber`）与 SSRF 防护**：统一遮蔽 Bearer / Basic 认证头、常见密钥前缀（`sk-`、`ghp_`、`AKIA`、`AIza`、`xox`、`glpat`、`hf_`）、PEM 私钥块与 URL 内嵌口令，覆盖模型错误、搜索错误、命令输出、桌面日志、请求诊断落盘与脱敏诊断包（`sanitized=true`）。设置接口绝不返回明文密钥。`web_fetch` 在跟随公网重定向（最多 5 跳）时每跳均重新阻断回环、RFC1918 私网、链路本地、CGNAT 与 IPv6 ULA 地址。
- **POSIX 文件权限与保留策略**：在 POSIX 宿主机上，`.pilot/pilot.db` 与 `.pilot/debug-requests/` 默认收紧为 `0600`。运行数据默认永久保留；配置正数 `PILOT_RETENTION_DAYS` 后每日清理过期事件、快照与 trace（不等同于密码学擦除，且保留会话本身），`PILOT_RETENTION_SNAPSHOTS_MAX_MB`（默认 `1024`）用于约束快照磁盘占用。

---

## 6. 远程访问

默认 `PILOT_SECURITY_MODE=local` 严格绑定 `127.0.0.1`。切换至 `PILOT_SECURITY_MODE=token` 后，任意持有 `PILOT_SECURITY_TOKEN` 的客户端都可访问——当前**没有**用户、角色或会话级权限隔离。

切勿将 Pilot 端口直接暴露到公网。确有远程访问需求时：
1. 将 Pilot 部署在 TLS 与受维护的认证反向代理之后；
2. 明确配置 `PILOT_SECURITY_ALLOWED_ORIGINS`、`PILOT_SECURITY_ALLOWED_HOSTS` 与 `PILOT_SECURITY_RATE_LIMIT`；
3. 保持 `PILOT_SECURITY_AUDIT=true`，并妥善保护反向代理访问日志（浏览器原生 `EventSource` SSE 客户端在无法自定义请求头时可能通过 `?token=` 查询参数传递令牌）。

---

## 7. 报告安全漏洞

请遵循 [SECURITY.md](../../SECURITY.md) 通过私密渠道报告安全漏洞。切勿在公开 Issue 或截图中粘贴 API 密钥、访问令牌、个人隐私数据或未脱敏日志。

---

## 相关文档

- [MCP 信任模型](design-mcp-trust.md) — 启动配置与工具定义加密钉住机制
- [Windows 命令沙箱](windows-sandbox.md) — Windows 受限令牌沙箱与 ACL 修复回滚
- [浏览器自动化与 Ego Lite](browser-automation.md) — 浏览器隔离、Ego Lite 桥接与隐私控制
- [范围与边界](scope.md) — 明确不承诺事项与不覆盖范围
- [配置参考](configuration.md) — 全部安全、沙箱与保留策略环境变量
