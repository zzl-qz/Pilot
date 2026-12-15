# 故障排查与 FAQ

[English](../troubleshooting.md) | [简体中文](troubleshooting.md)

> 最后更新：2026-12-15

本排错手册覆盖 Pilot 在启动、模型端点、权限与命令沙箱、浏览器（Playwright / CDP / Ego Lite）、手机配对以及本地存储维护中的高频问题与恢复步骤。

---

## 1. 30 秒快速诊断清单

在翻查日志之前，先收集以下基础状态：

1. 检查服务端健康状态与沙箱报告：
   - **macOS / Linux**：`curl -s http://127.0.0.1:9999/api/health`
   - **Windows PowerShell**：`Invoke-RestMethod http://127.0.0.1:9999/api/health`
2. 打开 **设置 → 诊断**，核对运行时形态（`classes` / `jar`）、`dataDir`、`tempDir` 以及 `sandbox.available` / `sandbox.enforcement`。
3. 提交问题报告前，点击 **设置 → 诊断 → 导出诊断**（`GET /api/diagnostics/export?sessionId=...`）生成脱敏诊断包（`sanitized=true`）。
4. 运行本机命令行诊断脚本检查最近失败或指定会话/运行：`node scripts/run-diagnostics.mjs --latest-failed`（或 `node scripts/run-diagnostics.mjs <runId|sessionId> [--json]`）。

---

## 2. 启动、端口与运行时自动准备

### `9999` 端口已被占用
改用其他端口启动：
- macOS / Linux：`bash start.sh --server.port=10001`
- Windows PowerShell：`.\start.cmd --server.port=10001`

### 在 Windows Git Bash 下运行 `start.sh` 报错
`start.sh` 会显式拒绝 Windows Git Bash，以避免 POSIX/Win32 路径转换异常。请改在 PowerShell 或命令提示符中运行 `.\start.cmd`。

### 在 Java 25 上直接运行 JAR 时报 `sqlite-jdbc` 本地访问错误
Java 25 要求为加载本地库的 `sqlite-jdbc` 显式授予本地访问权限：
```sh
java --enable-native-access=ALL-UNNAMED -jar pilot-server/target/pilot-server-*.jar
```

### Alpine / musl Linux 上自动准备 Java / Node 失败
Linux 自动运行时准备目前仅面向 **glibc** 发行版。在 musl 系统上请手动安装 Java 25 与 Node 22 并配置 `JAVA_HOME` 与 `PATH`（见 [源码环境自动准备](../../SOURCE_ENVIRONMENT.md)）。

### Electron 桌面窗口未自动弹出
- 检查是否设置了 `PILOT_DESKTOP_LAUNCH=false`；
- 任何时候都可以直接在浏览器访问 <http://localhost:9999> 使用完全一致的工作台；
- 可执行 `npm --prefix pilot-desktop ci` 重装桌面端依赖，并用 `npm --prefix pilot-desktop test` 验证。

---

## 3. 模型端点、超时与故障转移

### 回复内容是模拟文本（Mock 模式）
当前未配置 `PILOT_MODEL_API_KEY` 且未选中真实模型预设。请在 **设置 → 模型** 中填入云端 API Key，或配置免密钥本机服务（Ollama、LM Studio、llama.cpp、vLLM）。

### 深度推理轮次请求超时
- 默认单次请求总超时为 `900s`（`PILOT_MODEL_TIMEOUT_SECONDS`），流式无数据等待超时为 `150s`（`PILOT_MODEL_IDLE_TIMEOUT_SECONDS`，设为 `0` 表示跟随总超时）；
- 可在 **设置 → 模型** 中按端点与模型分别调整超时，无需重启服务。

### 自动备用故障转移未触发
备用预设故障转移仅在 HTTP `429`/`401`/`402`/`403` 重试耗尽或传输断连时触发。按设计，Pilot **不会**针对 `400` 参数错误、上下文窗口超限或用户主动取消执行盲目转移。

### 如何安全排查发往模型的原始请求
设置 `PILOT_DEBUG_DUMP_MODEL_REQUESTS=true`，系统会将经 `SecretScrubber` 脱敏后的请求载荷落盘至 `.pilot/debug-requests/`（POSIX 权限 `0600`）。排错完成后建议关闭以减少磁盘写入。

---

## 4. 权限、OS 命令沙箱与 Windows ACL

### Windows 下命令被拒绝，退出码 `127` 且含 `pilot-sandbox:` 错误
Pilot 的 Windows 沙箱严格遵循 **fail-closed**：一旦 `pilot-sandbox.exe` 缺失、启动冒烟失败或 ACL 授权失败，就会拒绝裸跑命令。请按以下步骤排查：
1. 在 `GET /api/health` 或 **设置 → 诊断** 中查看 `sandbox.detail` 与 `sandbox.repairHint`；
2. 确认 `<dataDir>/bin/pilot-sandbox.exe` 存在（或运行 `.\scripts\build-windows-sandbox.ps1` 构建）；
3. 确认 `pilot-sandbox.exe` **没有**存放在带 Low 完整性标签的目录中（否则会导致 `SetNamedSecurityInfo` 返回错误码 `5`）；
4. 运行无损 ACL 修复脚本：
   ```powershell
   .\scripts\repair-windows-sandbox-acl.ps1 -Path "C:\work\my-repo" -AllowRoot "C:\work\my-repo"
   ```
5. 查看 `.pilot/acl-repair/acl-report.jsonl`：若 `nextAction=stop`，说明存在显式 `DENY` ACE 或非当前用户目录归属，需手动处理；任何时候都可通过 `.pilot/acl-repair/acl-restore.ps1` 回滚 ACL。

### 常规命令被 `CommandRiskGuard` 拦截
硬红线（删除 `/`、家目录、工作区根目录或工作区外路径）即使在 `AUTO` 模式下也不可绕过。请将命令作用范围收紧至当前工作区内部，或在 Pilot 之外手动执行系统管理操作。

### 沙箱内命令无法下载依赖
- 在 `WORKSPACE_WRITE` 模式下，macOS / Linux 默认允许沙箱命令出网（`PILOT_EXECUTION_COMMAND_NETWORK=true`）；若曾将其设为 `false`，请重新开启或提前预热缓存；
- 若启用了 `PILOT_EXECUTION_ISOLATION=container`，容器出网默认关闭（`PILOT_EXECUTION_NETWORK=false`），仅在刷新依赖缓存时按需开启；
- 若仅当前会话处于只读沙箱，请检查 **设置 → 命令沙箱 → 当前会话**（`GET /api/sessions/{id}/sandbox-mode`）。

---

## 5. 浏览器、CDP 与 Ego Lite

### 首次运行 `/browser` 启动较慢
默认 `PILOT_BROWSER_LAZY=true` 会在首次使用时才下载并初始化 Playwright Chromium，后续运行直接复用 `.pilot/browser/browsers`。也可提前调用 `POST /api/settings/browser/prepare` 预热。

### 外部 Chrome CDP 拒绝打开或操作网页
- `PILOT_BROWSER_CDP` 仅接受本机回环地址（例如 `http://127.0.0.1:9222`）；
- 外部 CDP 会话强制校验主机白名单：`allow-hosts` 为空意味着**禁止访问任何站点**。请在 **设置 → 浏览器** 或 `PILOT_BROWSER_ALLOW_HOSTS` 中添加允许域名。

### `/ego-browser` 提示未检测到 `ego-browser` 或引导未完成
1. 确认本机已安装 Ego Lite 并在 Ego Lite 应用中完成了首次引导；
2. 若安装在非默认路径，请设置 `PILOT_EGO_BIN=/path/to/ego-browser`（或 `-Dpilot.browser.ego-bin=...`）；
3. 调用 `POST /api/settings/browser/probe-ego` 验证就绪状态；
4. 如需立刻改用内置 Chromium，直接将命令换为 `/browser` 即可。

### Agent 在登录、MFA、人机验证或支付页面停住
这是刻意设计的安全行为。支付页自动化交互被硬拦截，登录与人机验证会触发人工 `handoff`。请在浏览器面板或 Ego Lite 窗口中亲自完成该步骤，然后点击 **恢复（Resume）**。

---

## 6. 手机配对与连接

### Windows x64 提示「本地移动连接库加载失败」
`iroh_ffi.dll` 依赖 `VCRUNTIME140.dll`。请安装或修复官方 **Microsoft Visual C++ x64 Redistributable**，确保临时目录可写，并检查终端安全软件是否误隔离了该 DLL；切勿从第三方网站单独下载散装 DLL。

### Intel macOS 或 Windows ARM64 桥接拒绝启动
上游 `iroh` 1.1.0 未发布 Intel macOS 与 Windows ARM64 原生 FFI 库，Pilot 会在这些架构上显式拒绝启动桥接并给出明确原因，而非模糊崩溃。

### 源码检出后工作台不显示手机配对二维码
源码启动器（`start.sh` / `start.cmd`）不会自动编译可选的 Java 21 移动桥接。请安装 Java 21 并执行：
```sh
node scripts/mobile.mjs build-bridge
```
完成后重启 Pilot 服务。

### 手机端信号中断后提示「核对提交状态」
断网后 Pilot 绝不盲目重放未确认的审批或写操作。点击 **核对** 查询宿主机幂等回执，确认该操作是否已经生效。

---

## 7. 存储、备份恢复与自定义技能

### 服务启动时提示上次离线恢复未完成
停止服务后执行离线回滚：
```sh
java --enable-native-access=ALL-UNNAMED -jar pilot-server.jar maintenance rollback --data-dir=/path/to/.pilot
```

### 自定义技能未出现在 `/` 自动补全中
1. 打开 **设置 → 技能**，检查无效技能列表（`SkillCatalog.invalid()`）；
2. 确认 `SKILL.md` 包含合法的 `description`、体量不超过 **2,000 行 / 128 KB**，且声明的 `requires` 契约全部存在于 `GET /api/maintenance/contracts`；
3. 检查是否被更高优先级作用域（`PROJECT > USER > BUILTIN`）或系统保留斜杠命令遮蔽；
4. 若属于外部兼容目录技能（`~/.agents/skills`、`~/.claude/skills`、`~/.cursor/skills`），确认未将 `PILOT_SKILLS_DISCOVER_USER_COMPAT` 设为 `false`。

---

## 相关文档

- [配置参考](configuration.md) — 核对精确的环境变量名与默认值
- [Windows 命令沙箱](windows-sandbox.md) — 详细 ACL 修复与回滚操作步骤
- [浏览器自动化与 Ego Lite](browser-automation.md) — 引擎模式、CDP 白名单与 Ego Lite 探测行为
- [部署与运维指南](deployment-and-operations.md) — 离线维护 CLI 与安全升级清单
- [可靠性：持久化、重启与长稳](reliability.md) — `SIGKILL` 崩溃后的预期恢复语义
