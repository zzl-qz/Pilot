# 桌面宿主、原生加速层与移动伴侣端

## Purpose

定义 Pilot 跨平台客户端与底层原生能力契约，涵盖 Tauri v2 + Rust 桌面宿主安全边界与系统桥接、`pilot-native` 12 个 Rust crates 的 JDK 25 FFM 调用与纯 Java 优雅回退，以及基于 Kotlin/Compose 与 `iroh 1.1.0` QUIC 的 `pilot-mobile` Android 伴侣端。

## Requirements

### Requirement: Tauri v2 桌面宿主安全边界与系统桥接

桌面端 MUST 基于 `pilot-desktop-tauri/`（Tauri v2 + Rust + 系统原生 WebView，已完全替代历史 Electron）运行；`security.rs` 中的 `WorkbenchPolicy` MUST 强制仅允许回环地址（`127.0.0.1` / `localhost` / `[::1]`）加载工作台页面、校验 IPC 调用方来源、过滤外链协议并限制通知与拖拽路径上限；`bridge.js` MUST 仅在顶层窗口且源匹配 `EXPECTED_ORIGIN` 时冻结挂载 `window.pilotDesktop`。

#### Scenario: 非回环来源或子框架尝试访问桌面桥接被拒绝

- **WHEN** 桌面 WebView 导航至非回环地址或 iframe 页面尝试读取 `window.pilotDesktop` 或调用 Tauri IPC 命令
- **THEN** `bridge.js` SHALL 拒绝注入 `window.pilotDesktop`，Rust 侧安全守卫 SHALL 返回 `SecurityError::UntrustedIpcCaller` 或通过系统默认浏览器外开合法外链

#### Scenario: 原生系统能力桥接支持三平台桌面交互

- **WHEN** 前端在 Tauri 桌面环境中调用目录选择、读取剪贴板文件、系统通知、悬浮告警、主题同步或全局快捷键注册
- **THEN** `window.pilotDesktop` SHALL 通过冻结的受管 Tauri 命令调用 Rust 原生实现并在 Windows、macOS 与 Linux 上保持一致契约

### Requirement: pilot-native 12 Crates 原生加速与纯 Java 优雅回退

`pilot-native/` workspace MUST 维护 12 个职责清晰的 Rust crates（`pilot-ast`、`pilot-search`、`pilot-watch`、`pilot-sys`、`pilot-git`、`pilot-nlp`、`pilot-shell`、`pilot-media`、`pilot-pdf`、`pilot-websearch`、`pilot-core-native`、`pilot-exec`）；`pilot-core` MUST 通过 JDK 25 FFM `PilotNativeLibrary`（绑定 `pilot_native_version` / `pilot_native_call` / `pilot_native_free` 三符号、负缓存失败路径并限制载荷大小）调用进程内原生库，在原生动态库缺失、禁用或返回错误时 MUST 无缝回退至纯 Java 实现。

#### Scenario: 原生动态库缺失或调用失败时不中断核心功能

- **WHEN** 目标平台未编译或未找到 `pilot-core-native` 动态库，或某次 `PilotNativeLibrary.call(op, request)` 返回 `Optional.empty()`
- **THEN** 上层搜索、AST 解析、Git、PDF 或 Shell 检查调用方 SHALL 记录有限告警并自动回退至纯 Java 路径，确保服务端与核心工具仍可正常启动与执行

#### Scenario: 进程内 FFM 调用遵守内存与边界保护

- **WHEN** Java 侧通过 `PilotNativeLibrary.call` 传入请求 JSON
- **THEN** 桥接层 SHALL 校验操作名与 NUL 字节及 48 MB 请求上限，在受限 `Arena` 内执行调用并在 `finally` 中调用 `pilot_native_free` 释放 Rust 分配的内存

### Requirement: pilot-mobile Kotlin Compose 与 iroh 1.1.0 QUIC 伴侣端

`pilot-mobile/`（`:app` / `:transport` / `:bridge`）MUST 使用 Kotlin `2.2.21` 与 Jetpack Compose 构建 Android 伴侣端（minSdk 26 / targetSdk 35，携带支持 16 KiB 页大小的 `jna:5.18.1@aar`），并统一将 `pilot.irohVersion` 锁定为 `1.1.0`（规避 `1.2.0` 在 TUN/Fake-IP 环境下的原生 DNS 回归），通过免公网部署的 QUIC 通道与扫码配对安全接入本机 Pilot 服务端的受限审批与状态视图。

#### Scenario: 扫码配对后通过 iroh 1.1.0 通道查看任务进度并远程审批

- **WHEN** 用户在桌面/Web 工作台生成配对码并在 Android 端扫码建立 `iroh 1.1.0` 连接
- **THEN** 移动端 SHALL 经受限 Mobile API 与 `MobileRequestFilter` 鉴权实时同步会话状态并在离开工位时完成待审批操作的批准或拒绝

#### Scenario: 构建依赖校验防止误升级有 DNS 回归的 iroh 版本

- **WHEN** 开发者检查 `pilot-mobile/gradle.properties` 与 `:app`/`:bridge` 构建配置
- **THEN** 桌面桥接与 Android 端 SHALL 共同锁定 `pilot.irohVersion=1.1.0`，避免在 TUN/Fake-IP 网络环境下出现连接解析失败
