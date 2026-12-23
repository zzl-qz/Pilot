# 内置 IDE 工作区与调试体验

## Purpose

定义 Pilot 内置 IDEA 级 IDE 模式的编辑器自动保存与缩进智能交互、行号与断点槽调试入口、Run/Debug/Attach 与多语言调试适配器（JDI / Node / DAP）、LSP/Diff/行内改写（`Mod+K`）/PTY 终端堆栈跳转，以及 Cursor 风格 36px `IdeAgentHeader` 与悬浮侧栏抽屉行为。

## Requirements

### Requirement: CodeMirror 6 自动保存与执行前刷盘

IDE 编辑器 MUST 默认启用自动保存（`readIdeAutoSave` 默认 `true`，仅显式持久化 `false` 关闭），支持并发保存合并与 `isRecentlySelfSaved` 抑制避免外部变更误告警；在触发 Run、Debug 或向 Agent 发送新指令前，工作区 MUST 自动调用 `saveAllDirtyTabs` 将全部脏标签刷盘。

#### Scenario: 修改代码后直接运行或向 Agent 提问前自动落盘

- **WHEN** 用户在 IDE 编辑器中修改了一个或多个未保存文件后点击 Run/Debug 或在右侧 Agent 面板提交消息
- **THEN** `useIdeStore` SHALL 先将全部脏标签按 SHA-256 乐观锁保存至磁盘，再启动目标命令、调试会话或 Agent 运行
- **AND** 自保存完成后的短时间窗内文件监视回调 SHALL 被抑制，避免误报「外部修改冲突」

### Requirement: 文件缩进自动识别与智能回车及括号闭合

打开文本文件时编辑器 MUST 通过 `detectFileIndent` 自动识别实际缩进风格（如 4 空格 Java 含 Javadoc、2 空格 TS/JSON、Tab Go/Makefile）并在状态栏展示可切换指示器；编辑期间 MUST 支持智能回车缩进（`smartInsertNewlineAndIndent`）、成对括号自动闭合与退格成对删除（`ide-auto-brackets.ts`）以及垂直缩进辅助线。

#### Scenario: Java 与 TypeScript 混编项目自动沿用各自缩进

- **WHEN** 用户依次打开 4 空格缩进的 `.java` 文件和 2 空格缩进的 `.ts` 文件并执行回车或 Tab 缩进
- **THEN** CodeMirror 6 SHALL 自动为两个标签分别配置 4 空格与 2 空格缩进单元，并在括号之间按回车时自动展开缩进块与闭合行

### Requirement: 行号与断点槽点击设断点及悬停红点预告

CodeMirror 6 编辑器左侧槽位 MUST 同时支持点击行号或断点槽切换当前行断点，鼠标悬停未设断点行时 SHALL 展示低干扰红点预告；已设断点行 MUST 支持条件断点气泡配置并按当前编辑器行高精确定位，避免在窄屏或滚动时偏移。

#### Scenario: 点击行号切换断点并同步至调试会话

- **WHEN** 用户将鼠标移至代码行号处预览红点并单击左键
- **THEN** 编辑器 SHALL 立即在对应行切换断点状态、更新底部调试面板断点列表，并在活动调试会话存在时同步下发断点变更

### Requirement: Run、Debug、Attach 显式入口与多引擎调试后端

IDE 顶栏 `IdeRunBar`、状态栏、底部面板 `IdeBottomDock` 与 Search Everywhere MUST 提供常驻且显式的 Run、Debug 与 Attach 入口（其中 `.ide-dock-more` MUST 位于 `.ide-dock-tabs` 外部防止被 `overflow-y: hidden` 裁切）；服务端 `RunConfigurationService` 与 `DebugSessionManager` MUST 支持自动探测运行配置并驱动 `JavaJdiDebugAdapter`（JDI）、`NodeInspectorDebugAdapter`（Node Inspector）与 `StdioDapDebugAdapter`（标准 DAP）三种调试后端。

#### Scenario: 使用 JDI 或 Node Inspector 启动与附加调试

- **WHEN** 用户在 `IdeRunBar` 选择 Java 或 Node 运行配置并点击 `Debug`，或点击 `Attach` 附加至外部监听端口
- **THEN** `DebugController` 与 `DebugSessionManager` SHALL 启动对应适配器并建立调试会话，命中断点后在编辑器高亮暂停行并在底部面板展示调用栈、局部变量与表达式求值

### Requirement: LSP 语义智能、分屏 Diff、行内改写（Mod+K）与 PTY 终端堆栈链接

内置 IDE MUST 集成 `IdeLspService`/`LspPool` 提供跳转定义、查找引用、悬停文档与实时诊断，支持代码与工作树分屏 Diff 对比及基于 `IdeInlineEditService` 的 `Mod+K` 选区行内改写；内置 PTY 终端（`TerminalPtyLauncher`）MUST 支持跨平台交互式 Shell 并在输出中自动识别文件路径与行号堆栈链接实现一键跳转。

#### Scenario: 终端异常堆栈点击直达源码行

- **WHEN** PTY 终端输出包含工作区源码路径与行号的 Java / TypeScript / Rust 编译错误或异常堆栈并被用户点击
- **THEN** 前端 SHALL 通过 `navigateToFile` 直接在 IDE 编辑器打开对应文件并滚动高亮至出错行

### Requirement: Cursor 风格 36px IdeAgentHeader 与悬浮侧栏抽屉

IDE 右侧 Agent 面板顶栏 `IdeAgentHeader` MUST 采用紧凑单行 36px 高度布局，承载多标签会话切换、新建会话、后台活跃状态指示与悬浮历史会话抽屉（`IdeSessionHistoryPopover`）；在 IDE 模式下 `.app.ide-mode` MUST 使用单列 `minmax(0, 1fr)` 与 `.main { grid-column: 1; }` 防止 `<= 960px` 视口主区塌陷为 `0px`。

#### Scenario: 在 IDE 模式内切换多 Agent 标签与检索历史会话

- **WHEN** 用户在 `IdeAgentHeader` 中新建标签、切换正在后台运行的标签或打开历史会话弹层搜索历史对话
- **THEN** 面板 SHALL 在不退出 IDE 模式的前提下切换对应会话上下文，后台运行中的标签 SHALL 展示状态指示字形，且窄屏下 IDE 主编辑区保持可见不塌陷
