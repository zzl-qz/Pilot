# Design

## Context

Pilot 内置 IDE 基于 `pilot-web/frontend/` 中的 CodeMirror 6（`@codemirror/state 6.7.6`、`@codemirror/view 6.44.3`、`@codemirror/language 6.13.1`、`@codemirror/merge 6.13.0`）实现。变更动机与能力范围见 [proposal.md](./proposal.md)，行为契约见 [specs/ide-workspace-and-debug/spec.md](./specs/ide-workspace-and-debug/spec.md)。

现有架构与硬约束：
- **Java 分层与契约零影响**：本变更完全位于 `pilot-web/frontend/`，不触碰 `pilot-kit ← pilot-core ← pilot-server` 依赖方向、无环包依赖、`package-info.java`、`schema/` 或 `sdk/` 生成产物。
- **单文件 600 行红线**：现有 IDE 核心文件已接近上限（`CodeMirrorEditor.tsx` 568 行、`codemirror-theme.ts` 582 行、`ide.css` 574 行、`IdeSearchEverywhere.tsx` 593 行、`ide-persistence.ts` 568 行、`ide-store.ts` 559 行、`IdeEditorChrome.tsx` 536 行），新增功能必须拆入独立模块并严控既有文件增量。
- **前端设计与跨平台护栏**：纯语义 CSS Token（零硬编码色/渐变/模糊/`>=11px`/零 `!important`/零旧版变量别名）、禁裸 `<button>`/`<select>`、macOS `WKWebView` 内联 `<svg>` 显式宽高、`App.tsx` 保持标量选择器订阅。

## Goals / Non-Goals

**Goals:**
- 以零第三方依赖的纯前端 CodeMirror 6 扩展实现 IntelliJ IDEA 级文档注释默认只读渲染视图，底层 `EditorState.doc` 全程无改写。
- 精准解析 Pilot 仓库真实 Java / TypeScript / Rust 文档注释（含嵌套花括号 `<pre>{@code { ... }}</pre>`、`{@link #member}`、中英文混排折行与 `@param`/`@return`/`@throws` 标签表），同时保证 0 XSS 风险。
- 妥善处理编辑器的真实边界：单块槽位切换、只读防误删、划选复制、行号对齐、断点槽不误触、Diff/审阅/跳行/查找/诊断/暂停自动展开，以及大文件有界降级。
- 复用既有工具栏 `···` 菜单、Quick Open `>` 命令与 `Ctrl+Alt+Q` 快捷键，不新增冗余设置页或独立面板。

**Non-Goals:**
- 不实现 `{@link}` 跨文件/符号点击跳转（留待后续结合 LSP 扩展）。
- 不实现渲染态内所见即所得编辑，也不修改聊天区 Markdown 渲染。
- 不支持 Python 三引号 `"""..."""` 文档字符串解析。
- 不对文档注释内的代码块运行二次多语言语法高亮。

## Decisions

### 1. 模块拆分与行数红线控制
新增 3 个高内聚模块，最大限度减少对既有文件的侵入：
- `pilot-web/frontend/src/components/ide/ide-doc-comment-parser.ts`（纯函数、零 DOM 依赖，可直接在 `node:test` 跑完备单元测试）：
  - `supportsDocCommentRendering(langId)`：白名单判定支持语言（`java` / `kotlin` / `typescript` / `tsx` / `javascript` / `jsx` / `cpp` / `csharp` / `php` / `swift` / `dart` / `rust`）。
  - `scanDocComments(doc, langId)`：轻量词法状态机扫描 `/** ... */` 与 Rust `///` / `//!` 连续块，输出 `DocCommentSpan[]`（含 `id`、`from`、`to`、`startLine`、`endLine`、`indentCols`、`kind`、`raw`）。
  - `parseDocComment(span)`：剥离前导 `*` / `///`（在 `<pre>` 与 fenced code 内保留公共缩进基准），输出受控 `ParsedDocComment` AST（`blocks: DocBlockNode[]` 与 `tags: DocTagEntry[]`）。
- `pilot-web/frontend/src/components/ide/ide-doc-comment-render.ts`（CodeMirror 6 扩展与纯 DOM 渲染）：
  - `docCommentsStateField`、`setDocCommentsEnabledEffect`、`toggleDocCommentEffect`、`revealDocLineEffect`、`createDocCommentRenderExtension()`。
  - 纯 DOM 渲染器 `renderDocCommentDom(parsed, indentCols)`：严格使用 `document.createElement` + `textContent`，禁止对注释原文调用 `innerHTML`。
- `pilot-web/frontend/src/components/ide/ide-doc-comments.css`（纯语义 Token 样式，由 `CodeMirrorEditor.tsx` 导入）。
- 既有文件仅做最小接线：
  - `ide-persistence.ts`：新增 `IDE_RENDER_DOC_COMMENTS_STORAGE_KEY`、`readIdeRenderDocComments`（默认 `true`）、`writeIdeRenderDocComments` 及初始状态 `renderDocComments`。
  - `ide-store.ts`：新增 `setRenderDocComments(enabled)` action。
  - `ide-keymap.ts`：新增 `'toggle-doc-render'` 动作（三平台统一 `Ctrl+Alt+Q`，macOS 展示 `⌃⌥Q`，严格跳过 `AltGraph` 与 IME）。
  - `codemirror-theme.ts`：在 `createIdeEditableExtensions` 挂载 `docRenderCompartment` 与 `cm-ide-doc-gutter`。
  - `CodeMirrorEditor.tsx`：新增 `docRenderCompartment`，仅在 `activeDiffMode === 'code'` 且 `renderDocComments === true` 时启用，同步 `langId`、跳行 `revealNonce`、暂停行与诊断变更至扩展。
  - `IdeEditorChrome.tsx`：在 `ide-toolbar-more-menu` 增加 `渲染文档注释 ✓` `menuitemcheckbox`。
  - `IdeSearchEverywhere.tsx`（当前 593 行）：仅新增 1 条 `toggle-doc-render` 动作并精简 1–2 行长项写法，确保文件严格维持 `<= 600` 行。

*备选方案*：把解析和扩展塞进 `ide-code-folding.ts` / `codemirror-theme.ts`。放弃原因：既会冲破 600 行门禁，也会把无 DOM 纯解析逻辑与 CodeMirror 视图层强耦合，降低单测清晰度。

### 2. CodeMirror 6 渲染机制：`StateField` + `Decoration.replace({ block: true })` + `atomicRanges` + `transactionFilter`
- **为什么用 `StateField` 而非 `ViewPlugin`**：CodeMirror 6 明确规定包含 `block: true` 的 `Decoration.replace` 只能由 `StateField` 提供（否则运行时抛错），且 `StateField` 可随 `stateCacheRef` 跨标签切换自动保留各块展开状态。
- **为什么用 `Decoration.replace` 而非 `codeFolding`**：`codeFolding` 折叠后会把所有折叠项混入通用 `foldGutter` 箭头且替换成行内胶囊，无法呈现 IDEA 图 2 中独立的块级富文档卡片与专属铅笔/阅读槽位图标。
- **只读与复制体验**：
  - 渲染 `WidgetType` 容器设置 `user-select: text`、`cursor: text`，`ignoreEvent(event)` 对 `mousedown` / `mousemove` / `mouseup` / `copy` / `dblclick` 返回 `true`（允许原生划选与复制，且阻止点击卡片把光标置入隐藏源码）。
  - 仅在鼠标点击左侧槽位铅笔图标（或卡片右上角低干扰 hover 编辑按钮，键盘可聚焦 `role="button"`）时触发 `toggleDocCommentEffect`，展开为原始源码并将光标定位到该注释块首行聚焦。
- **光标移动与防误删保护**：
  - 提供 `EditorView.atomicRanges.of(...)` 覆盖当前处于渲染态的 `[from, to]` 区间，使上下左右键与选区移动平滑越过渲染块而不卡死在隐藏字符中。
  - 提供 `EditorState.transactionFilter`：当事务携带 `userEvent` 为 `delete.backward` / `delete.forward` / `delete.cut` / `input.type` 且 `changes` 触及任一处于渲染态（非展开态）的文档注释块范围时，拦截该变更事务并保持原状态（不静默删除只读文档注释）；对无用户键入标签的程序化事务、外部文件重载、Undo/Redo、LSP Quick Fix、Inline Edit 与 Hunk 接受/撤销一律放行。

*备选方案*：允许 `Backspace` 自动展开注释并同时删掉最后一个字符。放弃原因：违反用户要求的「默认只读」，且用户在类声明行首按退格调整空行时极易意外删坏注释结尾 `*/`。

### 3. 轻量词法扫描器与平衡括号 AST 解析器
- **扫描器设计**：单趟字符状态机（跳过单双引号字符串、模板字符串、Java 文本块 `"""..."""`、Rust 原始字符串 `r#"..."#`、单行注释 `//`），仅收集：
  - 以 `/**` 开头且非 `/**/` 且非全星号分隔线、以 `*/` 闭合的块级文档注释；
  - Rust 文件中连续的非空 `///`（外文档注释）或 `//!`（内文档注释）相邻行组（允许同缩进连续行合并为一块）。
  - 体积与数量护栏：扫描超过 `6000` 行停止；最多收集 `300` 个文档块；单块原文超过 `24 KB` 跳过渲染回退源码。
- **AST 解析细节**：
  - **前缀剥离**：块注释剥离首行 `/**`、末行 `*/` 及中间每行前导空白 + 单个 `*` + 至多 1 个空格；在 `<pre>` 或 fenced ` ``` ` 块内计算并保留相对缩进，完整还原如 `Hooks.java` 的 JSON 示例格式。
  - **平衡花括号内联标签**：专门手写 `readBalancedBraceTag(text, start)` 计数 `{` / `}` 深度，准确解析 `<pre>{@code { "hooks": { ... } }}</pre>`、`{@code .pilot/settings.json}`、`{@literal <T>}`、`{@link #register}`、`{@link ApprovalBroker#resolve resolve}`、`{@value}`。
  - **`{@link}` 语义展示**：无显式 label 时自动精简前导 `#`（如 `{@link #register}` 展示为 `register`，`{@link Foo#bar}` 展示为 `Foo.bar`），以 `--ft-code` / `--accent-primary` 语义胶囊渲染，区别于 `{@code false}` 的中性代码胶囊，视觉层次对齐 IDEA 图 2。
  - **中英文混排折行合并**：段落内软换行合并时，若前一行尾字符与后一行首字符均为 CJK（`\u3400-\u9FFF` / 全角标点）则直接拼接不插多余空格；否则以单个空格拼接。
  - **标签表**：识别行首 `@param <name> <desc>`、`@return` / `@returns`、`@throws` / `@exception <type> <desc>`、`@see`、`@deprecated`、`@since`、`@author`，归组渲染为紧凑双列定义表（支持如 `ApprovalBroker.resolve` 的单行纯 `@return` 注释）。
  - **零 XSS 构造**：HTML 标签采用严格白名单状态解析（仅识别 `p`、`br`、`pre`、`code`、`ul`、`ol`、`li`、`b`、`strong`、`i`、`em`、`a`），其余标签（含 `<script>`、`<img>`、`<iframe>`、`style` 等）按转义纯文本输出或剥离属性；`<a>` 仅放行 `https:` / `http:` / `mailto:` 协议并附带 `target="_blank" rel="noopener noreferrer"`；HTML 实体解码仅作用于 `document.createTextNode` 文本内容。

### 4. 槽位协调、冲突自动展开与交互细节
- **槽位布局**：新增 `cm-ide-doc-gutter` 位于 `cm-ide-run-gutter` 之后、`cm-foldGutter` 之前；配合 `EditorView.editorAttributes` 动态挂 `cm-has-doc-comments` / `cm-no-doc-comments`，无文档注释文件自动将槽位收为 `width: 0`（零水平像素浪费）。
- **图标与 `WKWebView` 护栏**：槽位图标 DOM 显式声明 `<svg viewBox="0 0 16 16" width="12" height="12" aria-hidden="true">`；点击槽位仅调用 `e.preventDefault(); e.stopPropagation()` 切换文档渲染状态，不冒泡触发断点设置。
- **自动退回源码触发矩阵**：
  1. `activeDiffMode !== 'code'`（`split` / `inline`）：`docRenderCompartment` 置空，Diff 视图全程源码。
  2. `inlineHunkReviewStateField` 处于激活状态且任意 Hunk 行区间与某文档块重叠：该块自动视为展开态，确保增删行与 Accept/Reject 控件可见。
  3. 光标跳转 / 外部定位（`revealNonce`、Go to Line、Find in Files、跳转定义）：派发 `revealDocLineEffect.of(line)` 自动展开包含目标行的文档块。
  4. 搜索面板选中匹配 / 任意非鼠标误点的选择落入渲染块内部（如 `@codemirror/search` 的 `findNext` / `findPrevious` 将 `selection.main` 置入块内部且 `from > block.from && to < block.to`）：在 `docCommentsStateField.update` 中自动将该块加入 `expandedKeys`，搜索命中立刻可见。
  5. 调试暂停行（`pausedLineInTab`）或诊断错误行跳转命中某文档块时自动展开该块。
- **单块状态键稳定性**：展开集使用基于文档映射的位置区间（`Map<number, boolean>` 随 `tr.changes.mapPos` 映射起始偏移，文档变化时重新对齐到对应扫描块），确保在上方新增/删除代码行时，下方已手动展开的注释块不会错位或意外弹回渲染态。

### 5. 前端设计系统与护栏逐项核对
- **纯语义 CSS Token**：`ide-doc-comments.css` 全部使用 `tokens.css` 既有变量：
  - 左侧文档竖线：`2px solid color-mix(in srgb, var(--ft-doc) 58%, transparent)`
  - 渲染正文色：`color-mix(in srgb, var(--ft-doc) 78%, var(--ink-secondary))`（Light/Dark 均满足 WCAG AA >= 4.5:1）
  - 行内 `{@code}` 胶囊：`background-color: var(--surface-elevated)` + `border: 1px solid var(--border-subtle)` + `color: var(--ink-primary)`
  - 行内 `{@link}` 胶囊：`background-color: var(--surface-elevated)` + `border: 1px solid var(--border-subtle)` + `color: var(--ft-code)`
  - 代码块 `<pre>`：`background-color: var(--surface-subtle)` + `border: 1px solid var(--border-subtle)` + `font-family: var(--font-mono)`
  - 字号下限：正文 `var(--text-md)`（13px）、代码胶囊/代码块 `var(--text-sm)`（12px）、标签名 `var(--text-xs)`（11px），严格 `>= 11px`；零硬编码色、零渐变、零 `backdrop-filter`、零 `!important`、零旧版变量别名。
- **组件约束**：React 工具栏菜单复用 `ActionButton`，CodeMirror DOM 控件使用 `<span role="button" tabindex="0">`，零裸 `<button>` / `<select>`，不新增 `ui/index` 或 `@astryxdesign/core` 根桶导入。
- **macOS `WKWebView` SVG**：所有槽位 `<svg>` 具备显式 `width="12" height="12"`；新增 CSS/TS 文件纳入 `ide-editor.test.mjs` 卫生守卫列表。
- **弹层与双模式**：菜单项复用既有 `.ide-toolbar-more-menu`（已脱离 `overflow: hidden` 裁切）；不修改 `App.tsx` 与 `src/lib/navigation.ts`，`CodeMirrorEditor` 仅增加单条标量订阅 `useIdeStore((s) => s.renderDocComments)`。

## Risks / Trade-offs

- **[Risk] CodeMirror 6 `Decoration.replace({ block: true })` 改变内容区高度，可能导致首次打开大文件或切换单块展开时滚动条轻微跳动** → Mitigation：块级替换在 `EditorState` 初始化阶段同步计算（非异步闪烁）；单块点击铅笔展开后立刻调用 `EditorView.scrollIntoView(block.from, { y: 'nearest' })` 锚定当前块顶部。
- **[Risk] 文档注释中出现极不规范的嵌套 HTML/未闭合 `<pre>` 或畸形 `{@code` 花括号导致解析越界或吞掉后续文本** → Mitigation：所有标签解析器设定向前扫描边界，未闭合 `{@code` / `<pre>` 按纯文本安全回退，并通过边界单测覆盖畸形输入。
- **[Risk] 既有 IDE 文件（特别是 `IdeSearchEverywhere.tsx` 593 行与 `codemirror-theme.ts` 582 行）临近 600 行质量门禁上限** → Mitigation：全部核心实现放在新建的 3 个独立文件，既有文件仅保留薄接线，并运行 `node scripts/quality-gate.mjs --changed` 与 `ide-editor.test.mjs` 静态校验行上限。
- **[Risk] 自定义词法扫描器在极少数非标准宏/正则字面量（如 JS `/\/\*\*/`）中误判注释起点** → Mitigation：扫描器仅在行首（忽略前导空白）识别 `/**` 起始（符合所有主流代码规范中独立文档注释的书写位置），天然规避行内正则字面量与行尾注释干扰。

## Migration Plan

- **上线方式**：纯前端增量特性，默认开启（`readIdeRenderDocComments` 未显式设置 `'false'` 时返回 `true`）；无需后端升级、数据库迁移或 Schema 同步。
- **用户即时降级**：用户可随时通过编辑器工具栏 `···` →「渲染文档注释」或命令面板一键关闭并持久化。
- **回滚策略**：由于核心逻辑隔离在新增 3 个文件且不修改持久化文件内容，若需紧急回滚仅需撤销对应原子提交或将 `readIdeRenderDocComments` 默认值切为 `false`，零数据兼容性残留。
