# 浏览器自动化与 Ego Lite

[English](../browser-automation.md) | [简体中文](browser-automation.md)

> 最后更新：2026-12-17

Pilot 为 Web 页面验收、表单流程与可视化排错提供受监督、可审计的浏览器自动化能力。Pilot 不会把无约束的浏览器脚本直接交给编码 Agent，而是通过隔离子代理（`browser_agent`）、多引擎 `BrowserRuntime`、毫秒级人工接管（**Take Control**）以及宿主机侧浏览器证据链完成闭环。

---

## 1. 三类浏览器引擎

可在 **设置 → 浏览器**（`GET/PUT /api/settings/browser`）中切换默认引擎，也可通过斜杠命令按单轮动态路由：

| 引擎模式 | 后端实现类 | 适用场景 | 默认状态 |
| --- | --- | --- | --- |
| **`builtin`** *（默认）* | `PlaywrightBackend`（`.pilot/browser/` 下的受管 Chromium） | 在右侧「浏览器」面板中进行可复现的无头/有头测试，零外部配置 | 按需懒准备（`PILOT_BROWSER_LAZY=true`） |
| **`cdp`** | `PlaywrightBackend` 通过本机回环 Chrome / Edge CDP（`PILOT_BROWSER_CDP`） | 连接本机已开启调试端口（`127.0.0.1:9222`）的 Chrome / Edge | 默认关闭，严格要求配置 `allow-hosts` |
| **`ego`** | `EgoBrowserBackend` + `ego-bridge-template.mjs` | 通过本机 **Ego Lite（`ego-browser`）** 复用真实已登录浏览器环境并与人工协同 | 默认关闭且零额外依赖；支持全局开启或单轮 `/ego-browser` 唤起 |

```mermaid
flowchart TB
    User["用户请求 (/browser 或 /ego-browser)"] --> Prep["AgentRunPreparation 与 BrowserMode.parse"]
    Prep -->|"普通轮次 / /browser"| RT["BrowserRuntime (当前全局引擎)"]
    Prep -->|"/ego-browser 或 ego-browser 技能"| EgoProxy["BrowserRuntime.forEgoSession() (单轮代理)"]
    RT -->|"mode=builtin / cdp"| PW["PlaywrightBackend (内置 Chromium 或回环 CDP)"]
    RT -->|"mode=ego"| Ego["EgoBrowserBackend (stdin JSON -> ego-browser nodejs)"]
    EgoProxy --> Ego
    PW & Ego --> Evidence["BrowserEvidenceService (.replay.json、截图、访问源站)"]
```

![Pilot 浏览器设置弹窗：三引擎切换器已选中 Ego Lite 桥接并展示运行时就绪徽章](../images/pilot-browser-ego-desktop.png)
***设置 → 浏览器** 弹窗展示三引擎分段切换器（`内置 Stealth` / `本机 Chrome (CDP)` / **`Ego Lite 桥接`** 激活）、运行时可用状态徽章、已探测的 `Ego Lite` 二进制版本、持久化配置开关以及本机 Chrome CDP 扫描/拉起控件。*

---

## 2. Ego Lite（`/ego-browser`）集成

Pilot 的 Ego Lite 集成（`EgoBrowserBackend`）通过结构化桥接直连本机安装的 `ego-browser`，无需让 Agent 执行裸 Shell 命令或放宽命令沙箱：

### 单轮定向路由，不改动全局配置
- 在提示词前加上 **`/ego-browser [URL 或任务]`**，或启用内置 **`ego-browser`** 技能。
- `BrowserMode.parse` 为当前轮次标记 `preferEgo`，`AgentRunPreparation` 将 `browser_agent` 路由至 `browserRuntime.forEgoSession()`。
- 你的全局浏览器引擎设置（`builtin` 或 `cdp`）对其他会话与后续普通轮次保持原样不变。
- 在 `pilot-web` 中，选择 `/ego-browser` 会自动把当前输入框切入 **`act`** 执行模式。

### 桥接传输、控制释放与能力矩阵
- **可执行文件发现**：优先解析 `PILOT_EGO_BIN` / `-Dpilot.browser.ego-bin`，再自动扫描跨平台标准安装路径。随时可通过 `POST /api/settings/browser/probe-ego` 探测就绪状态（只读 `--version` 检测，带 15 秒 TTL 缓存，绝不修改配置或弹窗）。
- **零 Shell 注入**：通过 `stdin` 向 `ego-browser nodejs` 发送结构化 JSON 载荷并由 `ego-bridge-template.mjs` 驱动。
- **轮次结束自动释放控制（`releaseTurnControl()`）**：浏览器轮次结束后，`BrowserBackend.releaseTurnControl()` 自动交还活跃自动化控制权，同时保留结果标签页，便于你直接查看或继续手动操作。
- **支持能力**：导航、DOM 快照/观测、截图、点击/输入/填表、原生剪贴板 `paste`、多步 `batch`、`task_space` 标签页移交与回收（`ACTIVE` / `HANDED_OFF` / `RELEASED`）、页面 `fetch` 以及受护栏约束的 `cdp`。
- **友好回退提示**：若本机未安装 `ego-browser` 或尚未完成首次引导，Pilot 会原样展示探测错误，并提示完成 Ego Lite 引导或改用 `/browser`（内置 Chromium）。

### 快速配置、探测与提示词示例

在已被 Git 忽略的 `pilot-server/src/main/resources/application-local.yaml` 中配置主机策略与下载上限（或通过 `PILOT_BROWSER_*` / `PILOT_EGO_BIN` 环境变量配置）：

```yaml
pilot:
  browser:
    lazy: true
    allow-hosts: docs.example.com,*.github.com
    deny-hosts: payments.example.com
    max-download-bytes: 52428800
```

探测本机 Ego Lite 就绪状态（只读探测，绝不修改配置或弹出窗口）：

**macOS / Linux：**

```sh
curl -s -X POST http://127.0.0.1:9999/api/settings/browser/probe-ego
```

**Windows（PowerShell）：**

```powershell
Invoke-RestMethod -Method Post http://127.0.0.1:9999/api/settings/browser/probe-ego
```

对比内置 Chromium 与单轮 Ego Lite 路由的输入框提示词写法：

```text
# 内置隔离 Chromium（适合本机开发服务器验收）
/browser 打开 http://127.0.0.1:5173，验证登录表单校验提示并截图。

# 单轮定向路由至 Ego Lite（复用已登录配置，不改动全局浏览器引擎设置）
/ego-browser 打开 https://docs.example.com/dashboard，检查顶部告警条，若出现 MFA 则暂停交接给我处理。
```

---

## 3. 内置 Playwright 运行时与外部 CDP

- **按需懒加载内置 Chromium**：默认配置（`PILOT_BROWSER_LAZY=true`、`PILOT_BROWSER_HEADLESS=true`）下，Chromium 存放在 `.pilot/browser/browsers`，仅在首次打开浏览器面板或发起 `/browser` 任务时准备；删除 `.pilot/` 即可彻底清理浏览器二进制。
- **空闲自动回收**：无头实例在 10 分钟无活动（且浏览器面板未处于查看状态）后自动关闭；有头模式（`PILOT_BROWSER_HEADLESS=false`）默认保持常开，除非显式设置 `pilot.browser.idle-shutdown-seconds`。
- **持久化登录配置**：开启 `PILOT_BROWSER_PERSISTENT_PROFILE=true` 或通过 `/api/browser/profiles` 管理按站点绑定的命名配置目录，可在重启后保留登录状态。
- **回环 CDP 辅助工具**：在 **设置 → 浏览器**（`POST /api/settings/browser/discover-cdp`、`probe-cdp`、`launch-cdp`）可自动发现或拉起本机可调试 Chrome / Edge。外部 CDP 严格拒绝非回环端点，且绝不操作 `allow-hosts` 以外的任何站点。

---

## 4. 子代理隔离、Take Control 与交互式录像

### 隔离的 `browser_agent`（引擎 v2）
- 运行在独立子代理上下文中，仅暴露浏览器动作——**零**文件系统工具、**零** Shell 权限，并在子代理内禁用 `evaluate`。
- 支持**三锚点元素定位（v2）**、嵌套同源 `iframe` 与开放 Shadow DOM 穿透、ARIA 树敏感字段脱敏、元素遮挡检测、HTML5/坐标 `drag`、视觉 `(x, y)` 坐标兜底、原生对话框处理、动态 `filechooser` 上传、多标签弹窗回收、`storageState`、网络 Mock、传统最多 50 步 sidecar `batch` 以及 **1–12 步确定性 `BrowserBatchExecutor` 验证链**（`navigate`/`fill_form`/`wait`/`click`/`assert_text`/`console`/`network`/`observe`/`screenshot`，失败默认立即短路并返回脱敏轨迹与视口截图，且 `browser_agent` 摘要显式透出已保存截图路径）。
- **宿主机侧保存归因**：浏览器观测核对动作、当前标签页、必需确认文案与源站修订版本，而非轻信单次按钮点击——杜绝保存接口返回 HTTP 500 却被误报为已完成。
- 多代理与子通道状态自动同步（`childLanes`），浏览器面板可清晰跟随当前活跃的 `browser_agent` 泳道。

### 实时镜像、Take Control 与人工交接
- 自动化驱动期间，浏览器面板持续展示蓝色控制边框与实时 SSE 镜像（`/api/sessions/{id}/browser/stream`）。
- 点击 **停止控制（Stop / Take Control）**（`POST /api/sessions/{id}/browser/stop-control`）可在毫秒级抢占中止正在运行的 `batch`/`wait`，并锁定后续自动化请求，直到用户显式恢复（`POST /api/sessions/{id}/browser/resume`）。
- 遇到登录、MFA、人机验证（CAPTCHA）或支付确认时，Agent 会触发 **`handoff`** 暂停并把控制权交给你在浏览器面板或 Ego Lite 窗口内亲自完成，完成后点击恢复（`POST /api/sessions/{id}/browser/handoff/resume`）。

### 零依赖过程录像与页面诊断
- 会话会在 `.pilot/browser-evidence/` 中记录 `.replay.json` 时间线，支持 `0.5x / 1x / 2x` 倍速回放、步骤轴跳帧以及在任意暂停帧上拖拽框选区域，把像素与比例坐标直接回填到输入框。
- 配套会话接口支持性能审计（`perf-audit`）、Lighthouse 检查（`lighthouse`）、堆快照（`heap-snapshot`）、网络限速（`throttle`）、TLS 证书检查（`cert`）与站点数据清理（`clear-site-data`）。

---

## 5. 浏览器安全护栏

所有浏览器引擎共享统一的宿主机侧安全护栏：

1. **源站与主机策略**：内置回环模式按端口严格隔离 `localhost`、`127.0.0.1` 与 `[::1]`；外部导航与 `fetch` 遵守 `PILOT_BROWSER_ALLOW_HOSTS` 与 `PILOT_BROWSER_DENY_HOSTS`（`deny` 始终优先）。
2. **敏感页遮挡与支付硬拦截**：登录 / MFA 与支付 / 结账页面向模型屏蔽 DOM 文本与元素元数据，并在截图与录像中遮挡或跳过帧；支付页面的自动化点击、输入与脚本在工具层硬拦截。
3. **Ego Lite 破坏性 CDP 黑名单**：`EgoBrowserBackend` 无条件阻断 `Network.clearBrowserCookies`、`Network.clearBrowserCache`、`Browser.close`、`Browser.crash` 与 `Browser.crashGpuProcess`，杜绝清空用户浏览器数据或导致浏览器崩溃的风险。
4. **页面内 `evaluate` 审批**：始终先走审批；选择站点级授权后仅向 `~/.pilot/workspace-allow.json` 写入动作级规则 `browser(evaluate:https://host)`（可随时撤销，且绝不放开上传、下载或敏感页）。
5. **上传与下载审查**：上传限定工作区白名单（≤ 10 个文件、单文件 ≤ 25 MiB、总计 ≤ 50 MiB）并高亮敏感文件名；下载拦截 39 种危险扩展名、危险 MIME、可执行魔数（`MZ`、`ELF`、`Mach-O`、`#!`、`.lnk`）及体积上限（`PILOT_BROWSER_MAX_DOWNLOAD_BYTES`，默认 50 MiB）。

---

## 相关文档

- [安全与隐私](security.md#3-浏览器隐私与安全边界) — 完整浏览器隐私与脱敏规则
- [技能、规则与斜杠命令](skills-and-rules.md) — 内置 `ego-browser` 技能与 `/ego-browser` 命令
- [配置参考](configuration.md#浏览器自动化与-ego-lite) — 全部 `PILOT_BROWSER_*` 与 `PILOT_EGO_BIN` 配置项
- [完成凭证、策略与任务交接](completion-capsule.md) — 宿主机 `browserEvidence` 如何写入完成凭证
- [故障排查与 FAQ](troubleshooting.md#5-浏览器cdp-与-ego-lite) — 排查 Chromium、CDP 与 Ego Lite 问题
