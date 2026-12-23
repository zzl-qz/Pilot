# 双模式工作台与 Markdown 渲染护栏

## Purpose

定义 Pilot 前端（React `19.3.1` + TypeScript `6.0.3` + Vite `6.0.7` + Zustand `5` + Immer + Astryx）在「对话」工作台与「IDE」双模式间的导航路由契约、Markdown 文件链接与冷启动响应重渲染行为，以及设计系统 CSS、受管组件、`WKWebView` SVG、弹层防裁切与 60fps 渲染性能护栏。

## Requirements

### Requirement: 对话与 IDE 双模式切换及模式感知导航

所有跨面板跳转（打开文件、查看变更 Diff、切换审阅视图、切换工作台/IDE 模式）MUST 统一通过 `src/lib/navigation.ts` 完成；进入 IDE 模式时 SHALL 记住并收起对话侧栏并在桌面视口退出时恢复，点击文件或 Diff 链接时 SHALL 依据当前 `ui.ideMode` 留在 IDE 编辑器或打开对话审阅抽屉。

#### Scenario: 模式感知打开文件与历史 Diff 回退

- **WHEN** 用户在 IDE 模式下触发 `navigateToFile(path, { line })` 或 `navigateToDiff(path, { runId })`
- **THEN** 目标文件 SHALL 直接在 IDE 的 CodeMirror 6 编辑器或分屏 Diff 视图中打开并定位到指定行
- **AND** 若历史轮次 Diff 中的文件已不在当前工作树，系统 SHALL 自动切回对话审阅面板查看历史快照并提示原因

### Requirement: Markdown 文件链接解析与冷启动工作区响应式重渲染

Markdown 渲染器 MUST 使用平衡括号扫描器解析工作区内相对路径、绝对路径、`file://` URI、行号与行号范围（支持含空格或圆括号路径与反引号标签），将其渲染为可点击 `.file-ref` 按钮而非暴露原始 Markdown 源码；`MarkdownBody` 与 `SplitSessionPane` MUST 订阅 store 中的有效 `workspace`，在冷启动异步回填 `workspace` 后自动 `reset` 重渲染。

#### Scenario: 冷启动工作区延迟回填后链接从外部路径升级为工作区可打开链接

- **WHEN** 页面冷启动渲染历史消息时 `workspace` 尚未就绪，随后会话快照回填有效工作区路径
- **THEN** 初始渲染 SHALL 将文件链接优雅降级为 `.file-ref.is-external-path` 按钮而不输出原始 `[text](path)` 源码
- **AND** `workspace` 回填后 `MarkdownBody` SHALL 自动重置渲染器并将链接升级为工作区内可点击定位的 `.file-ref`

### Requirement: 纯语义 CSS Token 与受管组件护栏

前端样式表 MUST 严格遵守纯语义 Token 规范：禁止硬编码颜色（hex / `rgb` / `rgba` / `hsl`）、禁止装饰性渐变、禁止 `backdrop-filter` 模糊、字号 MUST `>= 11px`、禁止引用已废弃的旧版 CSS 变量别名与 `!important`；TSX 组件 MUST 禁止新增裸 `<button>` 或 `<select>`，且禁止导入 `ui/index` 或 `@astryxdesign/core` 根桶路径。

#### Scenario: CSS 卫生测试与组件导入静态门禁拦截违规改动

- **WHEN** 样式文件新增硬编码颜色、`font-size: 10px`、`backdrop-filter` 或旧变量别名，或受管 TSX 文件新增裸 `<button>`
- **THEN** `css-hygiene.test.mjs` 与相关设计系统单测 SHALL 失败并指出具体文件路径与行号

### Requirement: macOS WKWebView 内联 SVG 显式尺寸护栏

全仓 TSX 文件中的每一个内联 `<svg>` 元素 MUST 具备显式 `width` 与 `height` 属性、带显式宽高的 `style` 对象，或位于 `webkit-svg-sizing.test.mjs` 白名单且对应 CSS 规则包含明确尺寸的受管类名，防止在 macOS Tauri `WKWebView` / Safari 下折叠为 `0×0px`。

#### Scenario: 新增无尺寸内联 SVG 被 AST 静态测试拦截

- **WHEN** 开发者在任意 `.tsx` 文件中新增既无 `width`/`height` 又无受管尺寸 class 的 `<svg>` 标签并运行 `webkit-svg-sizing.test.mjs`
- **THEN** TypeScript AST 静态测试 SHALL 判定失败并列出违规 `<svg>` 所在文件与位置

### Requirement: 弹层防裁切、壁纸层级与 App.tsx 60fps 标量选择器护栏

下拉菜单、气泡弹层与右键菜单 MUST 脱离 `overflow: hidden` / `overflow-y: hidden` 祖先裁切并确保在壁纸隔离层下覆盖底部停靠栏；`App.tsx` 等顶层壳组件 MUST 使用标量选择器订阅 Zustand store，避免高频流式事件引发整树重渲染掉帧。

#### Scenario: 弹层在壁纸隔离与窄屏模式下完整可点击

- **WHEN** 用户在启用壁纸背景或 IDE 底部栏溢出状态下打开权限菜单或「更多」弹层
- **THEN** 弹层 SHALL 渲染在所有停靠卡片之上且不被祖先 `overflow` 容器裁切，按下 `Escape` 后 SHALL 关闭并将焦点归还触发控件
