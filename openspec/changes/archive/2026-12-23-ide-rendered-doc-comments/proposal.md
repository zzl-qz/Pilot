# Proposal

## Why

Pilot 内置 IDE（CodeMirror 6）当前仅对文档注释执行常规语法高亮，打开 Java / TypeScript / Rust 等源码时（如 `Hooks.java`、`ApprovalBroker.java`），大段 `/** ... */` 中的 `*` 前缀、`<p>`、`<pre>{@code ...}</pre>`、`{@link #...}`、`@param` 等原始标记直接暴露在编辑区，既挤占垂直阅读视野，也容易在阅读代码时误触改坏注释格式。

JetBrains IntelliJ IDEA 提供「Rendered View for Documentation Comments」体验：文档注释默认以**只读排版视图**展示（隐藏原始语法噪声、渲染段落/行内代码胶囊/代码块/结构化标签、左侧竖线与槽位铅笔图标），仅在用户主动切换时展开为原始源码编辑。Pilot 目前尚未实现该能力，是因为 CodeMirror 6 原生不包含文档注释富渲染插件，前期优先完成了 import 折叠、断点槽、运行三角、智能缩进与行内 Hunk 审阅等基础 IDE 能力。

**落地难度评估：中等偏低（纯前端 CodeMirror 6 扩展，零后端/协议改动，预估 2–3 天含完整单测与 Playwright 实机验证）**。CodeMirror 6 已原生提供 `StateField` 驱动的块级替换装饰（`Decoration.replace({ block: true })`）、自定义 Gutter（`gutter()`）、原子选区（`EditorView.atomicRanges`）与事务过滤（`EditorState.transactionFilter`），项目现有 `ide-inline-hunk-review.ts` 与 `ide-code-folding.ts` 已跑通同套扩展机制；真正需要精细打磨的是嵌套花括号 `{@code { ... }}` 解析、行号/断点槽协调、只读防误删保护、查找/跳行/诊断/Diff 自动退回源码以及无 XSS 的纯 DOM 渲染。

## What Changes

- **默认只读文档注释渲染引擎（CodeMirror 6 扩展）**：
  - 新增纯函数文档注释扫描与 AST 解析模块，支持主流块级文档注释（Java / Kotlin / Scala / Groovy / TypeScript / TSX / JavaScript / JSX / C / C++ / C# / PHP / Swift / Dart 的 `/** ... */`）及 Rust 连续文档注释块（`///`、`//!`），严格跳过字符串字面量、行注释内假匹配、空注释（`/**/`）与纯装饰分隔线（`/***...***/`）。
  - 完整解析 Pilot 与真实工程高频文档语法：前导 `*` / `///` 剥离（保留 `<pre>` 与 fenced code 相对缩进）、中英文混排智能折行合并、平衡嵌套花括号的 `{@code ...}` / `{@literal ...}` / `{@link ...}` / `{@linkplain ...}` / `{@value ...}`、常用安全标签（`<p>`、`<br>`、`<code>`、`<pre>`、`<ul>`/`<ol>`/`<li>`、`<b>`/`<strong>`、`<i>`/`<em>`、安全协议 `<a>`）、Markdown 行内代码/代码块/列表/链接，以及 `@param` / `@return(s)` / `@throws` / `@exception` / `@see` / `@deprecated` / `@since` / `@author` 结构化标签表。
  - 通过 `StateField` + `Decoration.replace({ widget, block: true })` 默认将文档注释渲染为只读卡片视图（左侧文档绿竖线、缩进对齐、行内代码胶囊、代码块与标签表格），支持在渲染态内划选并复制文本；底层 `EditorState.doc` 全程零改写，不影响 SHA-256、自动保存、Undo/Redo、Git Diff 与 LSP 偏移。
- **IDEA 风格单块切换与只读防误删保护**：
  - 新增独立文档注释槽位（`cm-ide-doc-gutter`，无文档注释文件自动折叠为 `0px` 不占宽度）：渲染态显示铅笔图标（点击切换为该块源码编辑并将光标定位于块首），源码编辑态显示阅读图标（点击切回渲染视图）。
  - 注册 `EditorView.atomicRanges` 避免键盘上下移动卡入隐藏源码；通过 `EditorState.transactionFilter` 拦截用户键盘直接删除/覆写处于只读渲染态的文档注释块（避免紧邻下行按 `Backspace` 误删整段注释），同时不阻断程序化/外部同步、撤销、替换或 Hunk 撤销事务。
  - 自动退回源码保护：在并排/行内 Diff 视图、行内 Hunk 审阅覆盖块、跳转定位（`revealNonce` / Go to Line / Find in Files / 符号定义）、诊断报错行命中、调试暂停行命中或当前搜索匹配落入文档块内部时，自动展开对应块为源码，避免内容不可见。
- **全局持久化偏好、菜单与快捷键入口（复用既有界面，不新开面板）**：
  - 在 `ide-persistence.ts` / `ide-store.ts` 新增 `renderDocComments` 持久化偏好（`localStorage` 键 `pilot.ide.renderDocComments`，默认 `true`）。
  - 在工具栏 `···` 菜单（`IdeEditorChrome.tsx`）增加 `渲染文档注释 ✓` 复选菜单项；在 `IdeSearchEverywhere.tsx` 命令面板（`>`）增加「切换文档注释渲染视图」动作；在 `ide-keymap.ts` 与编辑器键位中对齐 IDEA 快捷键 `Ctrl+Alt+Q`（macOS `⌃⌥Q`）切换当前光标处注释块或全局渲染态。

## Capabilities

### New Capabilities

（无新增顶层 capability，本变更归属现有 `ide-workspace-and-debug` 能力域。）

### Modified Capabilities

- `ide-workspace-and-debug`: 新增「文档注释默认只读渲染视图与单块/全局切换」需求，规范支持语言、安全解析与富展示形态、默认只读防误删、槽位图标切换、冲突场景自动展开源码及超大文件性能护栏。

## Impact

- **受影响模块**：
  - `pilot-web`（唯一代码改动模块）：仅涉及 `pilot-web/frontend/src/components/ide/`、`pilot-web/frontend/src/lib/ide/` 及 `pilot-web/frontend/scripts/` 下前端源码与单测/烟测脚本；不新增任何 npm 第三方依赖。
  - `pilot-kit` / `pilot-core` / `pilot-server` / `pilot-desktop-tauri` / `pilot-native` / `pilot-mobile`：无源码改动（桌面端 Tauri WebView 复用 `pilot-web` 构建产物）。
  - **契约与 Schema**：不涉及 Java DTO、SSE 事件类型或 REST 接口变更，**无需**执行 `node scripts/gen-schema.mjs`。
- **非目标（Out of Scope）**：
  - 不实现 `{@link}` 点击跳转至目标类/方法定义（可作为后续独立增量结合 LSP 补齐，本次以高可读引用胶囊呈现）。
  - 不在渲染视图内做所见即所得（WYSIWYG）富文本编辑，编辑仍统一回切原始注释源码。
  - 不解析 Python 三引号 `"""..."""` 文档字符串（因缺乏轻量级上下文判定易与多行 SQL/模板字符串混淆，留待后续基于语法树节点精确接入）。
  - 不对 `/** ... */` 内部代码块再做二次多语言词法高亮（保持统一等宽语义着色，控制复杂度与渲染性能）。
  - 不修改 `CodeMirrorEditor` 之外的聊天区 Markdown 渲染或非文本文件预览器。
- **跨平台影响评估（Windows / macOS / Linux & 浏览器）**：
  - **快捷键**：macOS 使用 `Ctrl+Alt+Q`（展示 `⌃⌥Q`，避免与 macOS 系统 `⌘Q` 退出应用及 `AltGr` 冲突），Windows / Linux 使用 `Ctrl+Alt+Q`（严格跳过 `AltGraph` 修饰键与 IME 组合态 `isImeComposing`）。
  - **渲染与 SVG 兼容**：macOS Tauri `WKWebView` 与 Safari 下所有槽位内联 `<svg>` 显式声明 `width`、`height` 与 `viewBox`（通过 `webkit-svg-sizing.test.mjs` 静态守卫）；CSS 仅使用标准 `color-mix(in srgb, ...)` 与语义 Token，零 `backdrop-filter` 与硬编码色值。
  - **复制与剪贴板**：渲染块保留原生 `user-select: text`，三平台浏览器与 WebView 均支持原生划选与 `Cmd/Ctrl+C` 复制；若处于不支持 `localStorage` 的受限浏览器环境，`safeLocalStorage()` 自动降级为内存态默认开启，不静默崩溃。
- **安全/权限影响评估**：
  - **外部数据信任边界**：工作区源码注释属于不可信输入（可能包含恶意 `<script>`、`onerror=`、`javascript:` 链接或畸形深层嵌套 HTML 实体）。解析器 MUST 严禁对注释原文调用 `innerHTML` / `insertAdjacentHTML`，所有渲染节点一律经受控 AST 转 `document.createElement` + `textContent` 构建；`<a href>` 严格白名单放行 `http:` / `https:` / `mailto:` 并强制 `rel="noopener noreferrer"`，其余协议降级为纯文本。
  - **DoS 防护与路径/沙箱边界**：解析器仅在前端内存对已加载编辑器文档运行，不触碰文件系统、OS 沙箱或后端接口；对单文件扫描行数、注释块数量（上限 `300` 块）与单块体积设硬性上限，超出部分优雅回退为原始源码展示，防止恶意超大注释阻塞主线程。
