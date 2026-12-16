# Pilot 轻量原生桌面壳（Tauri v2）

基于 **Rust + Tauri v2** 的跨平台轻量原生桌面宿主，复用操作系统原生 WebView（macOS WKWebView / Windows WebView2 / Linux WebKitGTK），与 `pilot-server` 的 `DesktopWindowLauncher` 无缝协同并在未安装时平滑回退到既有 Electron 桌面壳。

## 核心能力与安全边界

1. **安全回环原点边界（`src-tauri/src/security.rs`）**
   - 仅允许加载本机回环地址（`127.0.0.1` / `localhost` / `[::1]`）且位于显式授权端口上的工作台页面。
   - 自动剥离 URL 中的 `controlToken` 查询参数，防止控制令牌落入历史记录或错误页。
   - 外部 `http://` / `https://` 链接和弹窗一律委派给操作系统默认浏览器打开；`file:` / `javascript:` / `data:` / 含内嵌凭据的 URL 全部阻断。
   - 所有特权 Tauri IPC 命令均二次校验窗口标签（仅 `main` / `workspace-*`）、主框架标志与当前页面原点，并结合 `capabilities/default.json` 最小权限清单拦截任意非工作台页与子 iframe 越权。

2. **启动参数与本地控制通道（`src-tauri/src/control.rs`）**
   - 兼容 `DesktopWindowLauncher` 环境变量（`PILOT_URL`、`SERVER_PORT`、`PILOT_CONTROL_TOKEN`、`PILOT_BROWSER_HOME`、`PILOT_DESKTOP_ENDPOINT`）与 CLI 参数（`--url`、`--port`、`--token`、`--control-port`、`--allowed-port`、`--endpoint-file`、`--minimize-to-tray`）。
   - 绑定仅限回环（`127.0.0.1`）的 JSON HTTP 控制服务，采用常量时间令牌校验（`X-Pilot-Token`）：
     - `GET /health`：最小存活探针
     - `GET /status`：窗口与运行态摘要（不暴露密钥）
     - `POST /focus`：恢复并聚焦主工作台窗口
     - `POST /open-workspace`：在授权回环原点内打开新工作区窗口
     - `POST /shutdown`：触发优雅退出与端点清理
   - 原子写入兼容 `DesktopWindowLauncher.alreadyOpen()` 的 `desktop-browser.json`（Unix 权限 `0600`），退出时按 PID 校验清理。

3. **系统级原生能力（`src-tauri/src/lib.rs`）**
   - 单实例保护（二次启动自动唤醒已有主窗口）
   - 系统托盘（显示/隐藏工作台、新建工作区窗口、关闭时最小化到托盘切换、退出 Pilot）
   - 系统原生通知命令（带原点校验与文本清洗）
   - 文件拖放路径桥接（`pilot://file-drop`，自动过滤 UNC 网络路径）
   - 跨平台关闭行为与优雅资源释放

## 开发与构建

### 平台前置依赖
- **macOS**：Xcode Command Line Tools（内置 WKWebView）
- **Windows**：Visual Studio C++ Build Tools + WebView2 Runtime（Windows 11 默认内置）
- **Linux**：`libwebkit2gtk-4.1-dev`、`libgtk-3-dev`、`libayatana-appindicator3-dev`、`librsvg2-dev`

### 常用命令

```sh
# 静态检查（零警告）与单元测试
cd pilot-desktop-tauri/src-tauri
cargo clippy --all-targets -- -D warnings
cargo test

# 构建当前平台发布版二进制
node pilot-desktop-tauri/scripts/build-tauri-desktop.mjs --release
```

### 在 `pilot-server` 中切换运行时

通过配置项 `pilot.desktop.runtime` 控制桌面宿主选择：
- `auto`（默认）：优先探测已构建或随包分发的 `pilot-desktop-tauri` 原生可执行文件，未找到时自动回退至 Electron。
- `tauri`：强制使用 Tauri 桌面壳。
- `electron`：强制使用 Electron 桌面壳。
