# Tasks

## 1. 文档注释扫描与安全 AST 解析引擎

- [x] 1.1 新建 `pilot-web/frontend/src/components/ide/ide-doc-comment-parser.ts`，实现语言白名单 `supportsDocCommentRendering` 与词法状态机 `scanDocComments`（支持 Java/Kotlin/TS/JS/C++/C#/PHP/Swift/Dart 的 `/** ... */` 及 Rust 连续 `///` / `//!` 块，跳过字符串/模板字面量/单行注释/空注释 `/**/`/纯装饰星号线，并强制 6000 行、300 块、单块 24 KB 护栏）。验证：纯 Node 单元测试覆盖上述全部正反向用例与上限截断。
- [x] 1.2 在 `ide-doc-comment-parser.ts` 实现 `parseDocComment` 受控 AST 解析：剥离前导 `*`/`///`（`<pre>` 与 fenced code 保留相对缩进）、中英文混排折行合并、平衡嵌套花括号 `{@code ...}` / `{@literal ...}` / `{@link ...}` / `{@linkplain ...}` / `{@value ...}`、白名单 HTML/Markdown（`<p>`/`<br>`/`<pre>`/`<code>`/`<ul>`/`<ol>`/`<li>`/`<b>`/`<i>`/安全协议 `<a>`）以及 `@param`/`@return`/`@throws`/`@see`/`@deprecated`/`@since`/`@author` 标签表（兼容单行纯 `@return` 注释）。验证：针对真实 `Hooks.java` 与 `ApprovalBroker.java` 注释样本及畸形/XSS 输入通过单元测试。

## 2. CodeMirror 6 只读渲染扩展与语义样式

- [x] 2.1 新建 `pilot-web/frontend/src/components/ide/ide-doc-comment-render.ts`，实现 `StateField` 驱动的 `Decoration.replace({ block: true })`、纯 DOM 渲染器（严禁对注释原文使用 `innerHTML`）、缩进对齐、`WidgetType.ignoreEvent` 划选复制支持、`EditorView.atomicRanges` 与防键盘误删的 `EditorState.transactionFilter`（放行程序化/撤销/外部同步事务）。验证：在 `EditorState` 单测中确认渲染态拦截 `delete.backward`、放行程序化修改、底层 `doc.toString()` 零变更。
- [x] 2.2 在 `ide-doc-comment-render.ts` 实现 `cm-ide-doc-gutter` 专用槽位（无注释自动折叠 `0px`、渲染态铅笔图标/源码态阅读图标且 `<svg>` 显式 `width="12" height="12"`）、位置映射的块级展开状态、`revealDocLineEffect`、搜索选中/Hunk 审阅重叠自动展开，以及 `Ctrl+Alt+Q` 编辑器键位绑定。验证：单测验证单块展开/收起、上方插行后展开块不漂移、跳行与 Hunk 重叠自动展开。
- [x] 2.3 新建 `pilot-web/frontend/src/components/ide/ide-doc-comments.css`，使用 100% `tokens.css` 语义 Token 实现左侧文档竖线、正文文档色、`{@code}` 与 `{@link}` 胶囊、代码块、结构化标签表、槽位图标与明暗双主题适配（零硬编码色、零渐变、零 `backdrop-filter`、字号 `>= 11px`、零 `!important`）。验证：接入卫生检查确保全部 CSS 约束通过。

## 3. 持久化偏好、编辑器接线与入口集成

- [x] 3.1 在 `pilot-web/frontend/src/lib/ide/ide-persistence.ts`、`ide-store.ts` 与 `ide-keymap.ts` 新增 `renderDocComments` 持久化读写（键 `pilot.ide.renderDocComments`，默认 `true`，存储不可用时降级内存态）、`setRenderDocComments` action 与 `'toggle-doc-render'` 快捷键定义（三平台 `Ctrl+Alt+Q`，macOS 展示 `⌃⌥Q`，跳过 `AltGraph` 与 IME）。验证：单元测试覆盖默认值、持久化读写、异常存储降级与三平台快捷键匹配。
- [x] 3.2 在 `pilot-web/frontend/src/components/ide/codemirror-theme.ts` 与 `CodeMirrorEditor.tsx` 接入 `docRenderCompartment`：普通代码视图按偏好启用、并排/行内 Diff 视图自动禁用、同步 `langId`、跳转 `revealNonce`、调试暂停行与 Hunk 审阅态，并导入 `ide-doc-comments.css`。验证：`CodeMirrorEditor` 切 Diff / 跳行 / 切标签状态缓存行为正常，且修改后的文件均 `<= 600` 行。
- [x] 3.3 在 `pilot-web/frontend/src/components/ide/IdeEditorChrome.tsx` 工具栏 `···` 菜单新增「渲染文档注释 ✓」复选菜单项，并在 `IdeSearchEverywhere.tsx` 命令面板（`>`）接入「切换文档注释渲染视图」动作（确保 `IdeSearchEverywhere.tsx` 行数严格 `<= 600`）。验证：SSR/渲染测试确认菜单项与命令动作存在且无裸 `<button>`。

## 4. 自动化测试、门禁与实机浏览器验证

- [x] 4.1 新增 `pilot-web/frontend/scripts/ide-doc-comments.test.mjs` 并在 `ide-editor.test.mjs` 卫生守卫列表纳入新建 3 个文件，覆盖解析器正反边界、嵌套 `{@code}`、XSS 协议拦截、只读防误删、槽位切换、冲突自动展开、持久化降级与 600 行/CSS/SVG 静态约束。验证：运行 `node --import ./scripts/register-typescript.mjs --test scripts/ide-doc-comments.test.mjs` 全绿。
- [x] 4.2 运行前端与仓库级校验门禁：`npm --prefix pilot-web/frontend run typecheck`、`npm --prefix pilot-web/frontend run check`、`npm --prefix pilot-web/frontend run test:unit`、`npm --prefix pilot-web/frontend run test:ide`、`node scripts/quality-gate.mjs --changed`，确认全部 0 错误通过。
- [x] 4.3 使用 Playwright / 实机浏览器在 Light 与 Dark 双主题下打开真实 `Hooks.java` 与 `ApprovalBroker.java`，核验默认只读渲染效果、缩进与行号对齐、点击槽位铅笔切换源码与切回渲染、划选复制、防误删、Diff 自动回源码与工具栏 `···` 全局开关，并按跨平台规范记录「兼容处理 / 模拟测试 / 实机验证范围」。
