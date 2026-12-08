# Pilot Wave 4 独立视觉总监与前端质量终审报告（2026-12-08）

> **终审基线提交**：`master` @ `77d8f272`（已集成 Wave 4 A/B/C/D/E/S 全部 6 支工程小队成果）
> **裁判角色**：Wave 4 阶段 3 · F 组独立视觉总监与前端质量终审裁判（Visual Director Judge）
> **审美与工程标尺**：Antigravity / Linear 一线大厂桌面工作台成品水准
> **高清截图产物目录**：`/tmp/pilot-wave4-visual-qa/`（共 **36 张**高清 PNG + 完整 `audit-report.json`，未提交进 Git 仓库）
> **可复跑验收脚本**：[`pilot-web/frontend/scripts/visual-director-audit.mjs`](../pilot-web/frontend/scripts/visual-director-audit.mjs)

---

## 终审裁决：`VERDICT: REJECT`

| 维度 | 结论 | 核心依据 |
| --- | --- | --- |
| **工程卫生与包体门禁（门禁 B）** | **PASS（工程指标全绿）** | `typecheck` & `build` 0 错误；`index-*.css` gzip **`46.55 kB`**（优于基线 `51.72 kB`，瘦身 `-10.0%`）；6 组设计系统护栏单测 **32/32 PASS**；裸 `<button>` 严格 **4 处**；`backdrop-filter: blur` **0 处**；暗色中性面 `|B-R| <= 4`；双轨旧变量外部引用 **0 处**；60fps 高频流式推流 **P95 = `16.7 ms` / Max = `16.8 ms` / 0 严重掉帧**。 |
| **自动化几何与运行时门禁（门禁 A）** | **FAIL** | 36 场景 `console.error = 0`、`pageerror = 0`、`docOverflowX = 0`、`containerOverflows = 0`；**但检出 6 处真实文本重叠（`ChangesPanel` 文件名撞击增删计数）与 19 处真实 WCAG 2.1 AA（< 4.5:1）对比度失败**。 |
| **视觉总监逐张真眼审图（门禁 C）** | **FAIL（2 项 P0 + 5 项 P1 + 4 项 P2）** | 整体设计语言已接近 Linear 高级炭黑/通透亮色质感（Onboarding、结果卡、成果沙箱、Settings 表现优异），但仍存在 **2 项不可放行的 P0 严重重叠惨案**（`ChangesPanel` 文件名与 `+42 -19` 字叠字；`390px` 移动端 `↓` 按钮压死 `等待选择` 胶囊）以及 **5 项 P1 硬伤**（`PlanReview` 批注 `×` 被裁切、`⌘K` 命令面板左右多出 110px 异常留白、`MessageQueue` 展开态被截断仅露 2px 残影、Split Diff 代码腰斩与词级 Diff 对比度仅 3.09:1、半透明 `--accent-surface` 叠加态多处跌破 4.5:1）。 |

**裁决结论**：按大厂设计总监零妥协标准，**坚决打回（`VERDICT: REJECT`）**，请总控按文末【小队精准返工清单】派发 **E 组（主责）、C 组、D 组、A 组** 完成定点精修后复跑 `visual-director-audit.mjs` 复审！

---

## 一、门禁 B：全站工程卫生与性能基准核验

### 1.1 构建与生产产物包体对比

命令：`cd pilot-web/frontend && npm run typecheck && npm run build`（0 错误，构建耗时 `2.49s`）

| 产物 Chunk | Raw 体积 | Gzip 体积 | 基线 / 门禁要求 | 判定 |
| --- | ---: | ---: | --- | --- |
| `index-BjwcKL7R.css`（主样式） | `331.24 kB` | **`46.55 kB`** | ≤ `51.72 kB`（Wave 3 基线） | **PASS（-5.17 kB / -10.0%）** |
| `vendor-ui-sNVZGqR6.css` | `263.28 kB` | `42.82 kB` | 独立供应商样式缓存分包 | PASS |
| `vendor-theme-CD8dFYBP.css` | `21.21 kB` | `3.63 kB` | 主题独立分包 | PASS |
| `Inspector-DZTCWf7R.css` | `32.06 kB` | `5.16 kB` | 按需懒加载 | PASS |
| `Settings-zlqtjZ8Y.css` | `27.39 kB` | `4.68 kB` | 按需懒加载 | PASS |
| `index-BoOXlj8j.js`（主入口 JS） | `473.23 kB` | `155.12 kB` | 主包健康拆离重面板 | PASS |
| `vendor-ui-CaVtfGhr.js` | `441.84 kB` | `142.96 kB` | 核心原语分包 | PASS |
| `vendor-ui-deferred-GxlqI-Mi.js` | `303.07 kB` | `99.06 kB` | 延迟组件独立拆离 | PASS |
| `vendor-react-I0jpKikV.js` | `223.22 kB` | `69.18 kB` | 框架稳定缓存分包 | PASS |
| `Inspector-CRgaIYFW.js` / `Settings-CW8RIPbh.js` | `165.26 kB` / `123.41 kB` | `51.66 kB` / `36.73 kB` | 重工作区按需加载 | PASS |

### 1.2 设计系统静态护栏与代码卫生独立复核

独立脚本遍历 `pilot-web/frontend/src/**/*.{tsx,ts,css}` 与运行全部 6 组设计系统护栏单测：

| 核验项 | 实测结果 | 门禁要求 | 判定 |
| --- | --- | --- | --- |
| 6 组 Wave 4 护栏单测（`design-system` / `css-hygiene` / `shell-layout` / `thread-craft` / `composer-craft` / `inspector-modals`） | **32 / 32 PASS**（`432.87ms`） | 100% 全绿 | **PASS** |
| 前端全量单测 `npm run test:unit` | `687 / 688 PASS`（仅 `markdown-stream-invariants.test.mjs:163` 因 worktree 缺少未入库本地 `docs/` 目录报 `ENOENT`） | 核心逻辑零回归 | PASS（环境目录说明） |
| 全站裸 `<button>` 数量 | **严格 4 处**（`ErrorBoundary.tsx`×3 + `DiffView.tsx`×1） | === 4 处白名单 | **PASS** |
| 全站业务 CSS `backdrop-filter: blur` | **0 处** | === 0 | **PASS** |
| 暗色纯中性表面与墨色偏色 `|B - R|` | **最大 `|B - R| = 4`**（`#0e0e10`/`#121214`/`#161618`/`#1c1c1e`/`#232326`/`#f4f4f5`/`#c8c8cc`/`#9a9a9e`） | ≤ 4 | **PASS** |
| 非 `tokens.css` 双轨未迁移旧变量引用 | **0 处**（`--bg`/`--panel`/`--line`/`--muted` 等全部清零） | === 0 | **PASS** |
| 非 `tokens.css` 硬编码 Hex / `rgba()` / `< 11px` 字号 | **0 / 0 / 0** | 全部清零 | **PASS** |
| 非 `tokens.css` `!important` 数量 | 19 处（全部位于 `ui-theme.css` Tooltip 覆盖与 `base.css` `[hidden]`/`prefers-reduced-motion`） | 业务组件 0 滥用 | **PASS** |
| 60fps 高频流式增量帧耗时（120 块连续 Delta @ 16ms） | **P50 = `16.7ms`，P95 = `16.7ms`，P99 = `16.8ms`，Max = `16.8ms`，>33.3ms = `0 帧`** | P95 ≤ 16.7ms 流畅无掉帧 | **PASS** |
| 真实运行时 `console.error` / `pageerror` | **0 / 0**（Chromium + Electron 全部 36 场景） | === 0 | **PASS** |

---

## 二、门禁 A & C：10 大核心场景 × 36 张高清截图逐屏评分总表

> 所有截图均由真实 Chromium 1440×900 / 1024×768 / 390×844 及真实 Electron 桌面窗口渲染，并经视觉总监使用 `read_file` **36/36 全量逐张肉眼审图**。

| 场景 | 截图文件（`/tmp/pilot-wave4-visual-qa/`） | 视口 / 主题 | DOM 几何 & 对比度审计 | 总监评分（0–10） | 核心视觉与缺陷摘要 |
| --- | --- | --- | --- | :---: | --- |
| **S1 首次空态 / Onboarding** | `01-empty-onboarding-light.png`<br>`01-empty-onboarding-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败 | **9.5 / 10** | 暗色纯中性炭黑高级感十足，亮色通透；就绪检查与 3 栏任务卡片留白节奏优秀，Composer 底部稳固居中。 |
| **S2 活跃多轮对话 + 流光叙事行 + 实时思考** | `02-active-thread-live-light.png`<br>`02-active-thread-live-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败 | **8.8 / 10** | 实时思考 2 行预览左竖线克制精致；顶栏运行胶囊清晰。小瑕疵：`rg_search` 英文原名未汉化（P2）；左侧 `ThreadNavigator` 孤立浮点略突兀。 |
| **S3 富 Markdown + 交互沙箱 + Plan 逐项批注** | `03a-rich-md-sandbox-light.png`<br>`03a-rich-md-sandbox-dark.png`<br>`03b-plan-review-light.png`<br>`03b-plan-review-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败 | **7.5 / 10** | 无斑马纹表格、代码块与明暗实时同步的 HTML 沙箱卡片极佳；**但 Plan 批注条右侧 `×` 删除按钮紧贴/被蓝框裁切（P1-1）**，且 Markdown 表格未支持 `\|` 转义（P2-4）。 |
| **S4 收尾结果态 + VerificationStrip** | `04-outcomes-verification-light.png`<br>`04-outcomes-verification-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败 | **9.4 / 10** | 人话错误卡、部分完成/阻塞项卡、已编辑文件卡与顶部琥珀色 `VerificationStrip` 层次分明，零视觉噪音。 |
| **S5 Hero Composer + 附件 + 全套 Dock 堆栈** | `05-composer-docks-light.png`<br>`05-composer-docks-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · **对比失败 Light:2 / Dark:1** | **7.0 / 10** | 主输入框主角感强；**但多 Dock 共存时 `MessageQueue` 处于展开态却被 `460px` 上限截断仅露 2px 残影（P1-5）**，且 `QuestionDock`「推荐」「需要你的选择」胶囊跌破 4.5:1（P1-3）。 |
| **S6 检查器：ChangesPanel（分栏 Diff + 批注）+ PreviewPanel** | `06a-inspector-changes-split-light.png`<br>`06a-inspector-changes-split-dark.png`<br>`06b-inspector-preview-light.png`<br>`06b-inspector-preview-dark.png` | 1440×900<br>Light & Dark | **6a 重叠 3×2=6 · 对比失败 6+4**<br>6b 全绿 | **4.5 / 10**（Changes）<br>**8.5 / 10**（Preview） | **存在最高危 P0-1：左侧文件列表 `composer.css` / `ToolNarrativeGroup.tsx` 与 `+42 -19` / `+7 -3` 严重字叠字！** Split Diff 长代码无提示硬截断、词级高亮对比度仅 3.09:1（P1-2）。Preview 语法高亮清爽，但工具栏折两行略碎（P2-4）。 |
| **S7 检查器：Browser + Commands + WorkProducts** | `07a-inspector-browser-light.png`<br>`07a-inspector-browser-dark.png`<br>`07b-inspector-commands-light.png`<br>`07b-inspector-commands-dark.png`<br>`07c-inspector-products-light.png`<br>`07c-inspector-products-dark.png` | 1440×900<br>Light & Dark | 7a/7c 全绿<br>**7b Light 对比失败 1** | **7.8 / 10**（Browser）<br>**8.6 / 10**（Commands）<br>**9.5 / 10**（Products） | `WorkProductsPanel` 交付详情+交互沙箱惊艳；`CommandsPanel` 暗色一流，浅色激活行「运行中」胶囊 4.08:1（P1-3）；`BrowserPanel` 同屏重复 3 个大红 `停止控制` 按钮（P2-1）。 |
| **S8 全局 `⌘K` 命令面板 + 工作区 Modal** | `08a-command-palette-light.png`<br>`08a-command-palette-dark.png`<br>`08b-modal-workspace-light.png`<br>`08b-modal-workspace-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败 | **6.8 / 10**（Palette）<br>**9.2 / 10**（Modal） | Workspace Modal 干净克制；**但 `⌘K` 命令面板因继承旧 `.modal` 的 `align-items: center`，内部左右多出 ~110px 空白且截断搜索提示，输入框带生硬默认蓝色聚焦方框（P1-4）**。 |
| **S9 设置工作台（外观 / 模型 / MCP / 诊断）** | `09a-settings-appearance-light.png`<br>`09b-settings-model-dark.png`<br>`09c-settings-mcp-light.png`<br>`09d-settings-diagnostics-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败 | **9.2 / 10** | 12 分类导航栏、外观色板、模型表单、MCP 信任卡片、诊断账本高度统一，无廉价渐变或毛玻璃；仅右上角关闭 `×` 初始聚焦框偏大（44×44px，P2-2）。 |
| **S10 紧凑 1024 / 移动 390 / 真实 Electron 桌面窗** | `10a-compact-1024-light.png`<br>`10a-compact-1024-dark.png`<br>`10b-mobile-390-light.png`<br>`10b-mobile-390-dark.png`<br>`10c-electron-desktop-dark.png`<br>`10c-electron-desktop-light.png` | 1024×768<br>390×844<br>1440×900 (Electron) | 0 水平溢出 · **10a/10c Light `.tab-count` 4.08:1** · **10b 对比失败 2/1** | **7.8 / 10**（1024）<br>**5.5 / 10**（390）<br>**9.0 / 10**（Electron） | 真实 Electron macOS 顶部 78px 红绿灯安全区精准生效；**但 390px 移动端存在 P0-2：`↓` 回底按钮直接压死 `等待选择` 胶囊！** 且 1024px 纵排 `ChangesPanel` 末行 `? 未跟踪文件` 被下方空态面板裁切 1/4（P0-1 关联）。 |

---

## 三、冷酷缺陷台账与精确修复指令（按严重级别排序）

### 🔴 P0 级阻塞缺陷（不修绝不准发版）

#### [P0-1] `ChangesPanel` 变更文件列表文件名与增删行数严重字叠字碰撞 + 纵排末行裁切
- **责任小队**：**Squad E**
- **截图证据**：
  - `/tmp/pilot-wave4-visual-qa/06a-inspector-changes-split-light.png`（左栏 `x=80..260, y=420..540`）
  - `/tmp/pilot-wave4-visual-qa/06a-inspector-changes-split-dark.png`（左栏 `x=80..260, y=420..540`）
  - `/tmp/pilot-wave4-visual-qa/10a-compact-1024-light.png` & `10a-compact-1024-dark.png`（右栏 `ToolNarrativeGroup.tsx+7 -3` 零间距相撞；第 4 行 `? 未跟踪文件` 底部被下方空态面板切掉）
- **自动化几何实测**：
  - `.change-row-name("composer.css")` × `.change-row-stat("+42 -19")` 重叠 **`20×17px`**
  - `.change-row-name("ToolNarrativeGroup.tsx")` × `.change-row-stat("+7 -3")` 重叠 **`31×17px`**
  - `.change-row-name("tokens.css")` × `.change-row-stat("+24 -18")` 重叠 **`5×17px`**
- **根因定位**：[`pilot-web/frontend/src/components/inspector/inspector.css#L266-L276`](../pilot-web/frontend/src/components/inspector/inspector.css#L266-L276)
  ```css
  #panel-changes .change-row.pilot-btn > span,
  #panel-changes .change-row.pilot-btn > span > span,
  #panel-changes .change-untracked-toggle.pilot-btn > span,
  #panel-changes .change-untracked-toggle.pilot-btn > span > span {
    display: flex; align-items: center; gap: var(--space-2); width: 100%; min-width: 0; overflow: visible;
  }
  ```
  Astryx `<Button>` 内部仅有一层包裹 `<span>`，因此 `> span > span` 直接命中了业务子节点 `.change-status`、`.change-row-main` 与 `.change-row-stat`，强行施加 `width: 100%; overflow: visible; flex-direction: row;`，彻底破坏了 `.change-row-main` 的纵向排版与 `ellipsis` 截断，导致长文件名直接横向冲进 `.change-row-stat` 上方叠字。
- **精确修复指令**：
  1. 删除 `> span > span` 通配选择器，仅保留 `#panel-changes .change-row.pilot-btn > span` 并设 `overflow: hidden`；
  2. 显式巩固子项盒模型：
     - `#panel-changes .change-status { flex: none; width: 18px; }`
     - `#panel-changes .change-row-main { display: flex; flex-direction: column; flex: 1 1 0; min-width: 0; overflow: hidden; }`
     - `#panel-changes .change-row-stat { flex: none; width: auto; margin-inline-start: auto; }`
  3. 核查非全屏纵排 `#change-files` 的 `max-height` 与 `padding-bottom`，确保 `? 未跟踪文件` 末行完整展示不被下方空态区遮挡。

#### [P0-2] `390px` 移动端回到底部 `↓` 按钮与 `等待选择` 浮动胶囊直接重叠遮字
- **责任小队**：**Squad C**
- **截图证据**：
  - `/tmp/pilot-wave4-visual-qa/10b-mobile-390-light.png`（`x=190..280, y=285..335`）
  - `/tmp/pilot-wave4-visual-qa/10b-mobile-390-dark.png`（`x=190..280, y=285..335`）
- **现象描述**：`390×844` 下 44×44px 圆形 `↓` 按钮直接压在 `等待选择` 状态胶囊左半部之上，肉眼可见「等」字被遮死成 `↓ 待选择`。
- **根因定位**：[`pilot-web/frontend/src/components/thread/thread-layout.css#L85`](../pilot-web/frontend/src/components/thread/thread-layout.css#L85) 与 [`#L113-L126`](../pilot-web/frontend/src/components/thread/thread-layout.css#L113-L126)：
  `.thread-bottom-dock` 使用非对称内边距 `padding-inline: max(48px, var(--conversation-gutter)) var(--conversation-gutter)`，使 `390px` 下 flex 中心向右偏移 `+18px`（`↓` 右缘达 `235px`），而 `.latest-hint` 采用绝对定位 `left: calc(50% + 26px)`（左缘在 `221px`），造成硬性 `14px` 水平侵入重叠。
- **精确修复指令**：
  - 彻底移除 `.thread-bottom-dock .latest-hint` 的 `position: absolute; left: calc(50% + 26px);` 魔法坐标；
  - 将 `.thread-bottom-dock` 改为对称 `padding-inline: var(--conversation-gutter)` 并使用标准 `gap: var(--space-2)` 让 `.conversation-latest` 与 `.latest-hint` 在正常 flex 流中并排居中，从机制上保证任意宽度、任意触控按钮尺寸永不重叠。

---

### 🟠 P1 级高优先级缺陷（必须精修后方可通过终审）

#### [P1-1] `PlanReview` 已保存批注条右端 `×` 删除按钮超出容器被边框裁切
- **责任小队**：**Squad C**
- **截图证据**：
  - `/tmp/pilot-wave4-visual-qa/03a-rich-md-sandbox-light.png` & `03a-rich-md-sandbox-dark.png`
  - `/tmp/pilot-wave4-visual-qa/03b-plan-review-light.png` & `03b-plan-review-dark.png`（方案第 1 步蓝框批注右端 `x≈1235, y≈568`）
- **根因定位**：[`pilot-web/frontend/src/components/thread/outcome-plan.css#L81`](../pilot-web/frontend/src/components/thread/outcome-plan.css#L81)（及 `#L86` `.plan-annotate-editor`）同时写了 `flex: 1 0 100%` 与 `margin-inline-start: var(--space-6)`（24px），令盒子总宽达到 `100% + 24px`，将右侧 `×` 按钮推出 24px 顶死在右边界上。
- **精确修复指令**：将 `.plan-annotation-pill` 与 `.plan-annotate-editor` 的 `flex` 改为 `flex: 1 1 calc(100% - var(--space-6)); max-width: calc(100% - var(--space-6)); box-sizing: border-box;`（`@media (max-width: 480px)` 重置为 `flex-basis: 100%; max-width: 100%;`）。

#### [P1-2] `ChangesPanel` Split 分栏 Diff 代码行无提示硬截断 + 词级 Diff 高亮跌破 WCAG AA（最低 `3.09:1`）
- **责任小队**：**Squad E**
- **截图证据**：`/tmp/pilot-wave4-visual-qa/06a-inspector-changes-split-light.png` & `06a-inspector-changes-split-dark.png`
- **实测数据**：
  - 浅色 `mark.diff-word-del`：`#bd232a` on `#e1abae` = **`3.09:1`**；`span.tok-fn` on `diff-word-add`：`#005fcc` on `#a5c4b4` = **`3.18:1`**；`span.tok-str` on `diff-word-del`：**`3.29:1`**；`mark.diff-word-add`：**`3.45:1`**；
  - 深色 `span.tok-fn` on `diff-word-add`：`#5caeff` on `#215d41` = **`3.31:1`**；`mark.diff-word-del`：`#ff746c` on `#6d3735` = **`3.54:1`**；`mark.diff-word-add`：**`4.14:1`**；
  - Split 分栏左右单元格长代码行被硬切（如 `=== 'r`、`item.status ==`），因隐藏滚动条无任何截断或可滚动提示。
- **根因定位**：[`pilot-web/frontend/src/styles.css#L2124-L2125`](../pilot-web/frontend/src/styles.css#L2124-L2125)（30% 词级高亮叠加在 8%/12% 行背景之上）与 [`#L2154-L2155`](../pilot-web/frontend/src/styles.css#L2154-L2155)（`overflow-x: auto; white-space: pre; scrollbar-width: none`）。
- **精确修复指令**：
  1. 将 `.diff-word-del` / `.diff-word-add` 背景收敛至轻透明度（浅色 `14%`、深色 `20%`）并在 `.diff-word-del, .diff-word-add` 内统一将正文/Token 提亮至高对比度（`color: var(--ink-primary)` 或暗/亮高对比映射），确保双主题词级高亮全员 `>= 4.5:1`；
  2. 为 Split 分栏代码行开启 `white-space: pre-wrap; overflow-wrap: anywhere;`（或支持与预览面板一致的显式换行切换/可见细滚动条），杜绝代码字符腰斩。

#### [P1-3] 半透明 `--accent-surface` 多层叠底引发全站 3 类蓝色胶囊/徽标跌破 WCAG AA（`3.92:1` – `4.44:1`）
- **责任小队**：**Squad A + Squad D + Squad E**
- **截图证据**：
  - `05-composer-docks-light.png` & `dark.png` & `10b-mobile-390-light/dark.png`（`QuestionDock` 胶囊）
  - `07b-inspector-commands-light.png`（激活态命令行的「运行中」胶囊）
  - `06a`/`10a`/`10c` 浅色（激活态检查器栏 `.tab-count` 数字 `3`）
- **自动化实测数据**：
  - `QuestionDock`「推荐」胶囊：**`3.92:1`**（浅色 `#005fcc` on `#c0d3eb`）、**`4.04:1`**（深色 `#5caeff` on `#2e4861`）；
  - `QuestionDock`「需要你的选择」胶囊：**`4.44:1`**（浅色 `#005fcc` on `#d3dfef`）；
  - `Inspector` `.tab-count`（`3`）与 `CommandsPanel`「运行中」胶囊：**`4.08:1`**（浅色 `#005fcc` on `#cdd6e1`）。
- **根因定位**：[`tokens.css#L114`](../pilot-web/frontend/src/styles/tokens.css#L114) / [`#L201`](../pilot-web/frontend/src/styles/tokens.css#L201) 的 `--accent-surface` 基于 `transparent` 混色；当 `StatusPill tone="info"`（`primitives.css`）或 `.tab-count`（`styles.css:218`）位于已被 `--accent-surface` 或 `--surface-active` 染色的容器之上时，二次/三次透明度叠加拉低对比度。
- **精确修复指令**：将 `StatusPill[data-tone="info"]` 与 `.tab-count` 的背景改为**基于不透明画布混色**：`color-mix(in srgb, var(--accent-primary) 8%, var(--surface-canvas))`（深色 `14%`），彻底杜绝父容器叠底衰减，一次性让全部 3 处回到 `≥ 5.2:1`！

#### [P1-4] 全局 `⌘K` 命令面板左右多出 ~110px 异常留白 + 搜索框带生硬默认蓝框
- **责任小队**：**Squad E**
- **截图证据**：`/tmp/pilot-wave4-visual-qa/08a-command-palette-light.png` & `08a-command-palette-dark.png`
- **现象描述**：600px 宽的弹层内部被收缩至 ~380px 并居中显示，左右两侧空出大片死白导致搜索 placeholder 被截断（`...打开检查器与设置..`）；同时 `<input>` 带有紧贴文字的生硬 2px 蓝框 `outline`，视觉上像未调样式的 Demo 组件。
- **根因定位**：[`CommandPaletteModal.tsx#L156`](../pilot-web/frontend/src/components/CommandPaletteModal.tsx#L156) 附带了旧 `.modal` 类，继承了 [`styles.css#L2808-L2816`](../pilot-web/frontend/src/styles.css#L2808-L2816) 的 `align-items: center; justify-content: center; padding: 24px;`；而 [`modals.css#L225-L229`](../pilot-web/frontend/src/components/modals.css#L225-L229) 未重置 `align-items: stretch; justify-content: flex-start; padding: 0;`。
- **精确修复指令**：移除 `CommandPaletteModal.tsx:156` 的旧 `.modal` 类（或在 `modals.css:225` 显式覆盖 `align-items: stretch; justify-content: flex-start; padding: 0; background: var(--surface-popover);`），同时将命令面板搜索 `<input>` 收口为无外框通栏样式（`outline: none; box-shadow: none;` + 底部 1px `--border-subtle` 发丝线）。

#### [P1-5] 多 Dock 共存时 `MessageQueue` 处于展开态却被截断仅露 2px 残影
- **责任小队**：**Squad D**
- **截图证据**：`/tmp/pilot-wave4-visual-qa/05-composer-docks-light.png` & `05-composer-docks-dark.png`（`y ≈ 650..700px`）
- **根因定位**：[`pilot-web/frontend/src/components/composer/composer.css#L688-L691`](../pilot-web/frontend/src/components/composer/composer.css#L688-L691) 将 `.composer-docks:has(.approval-dock, .question-dock)` 上限锁在 `min(460px, 52dvh)`；当审批卡 + 提问卡 + 排队区同时存在时，`MessageQueue` 标题栏按钮显示「收起」（展开态），但 2 条排队消息被完整切在 460px 以下，仅底边透出一条 2px 边框残影且无任何可滚指示。
- **精确修复指令**：在 `ApprovalDock` 或 `QuestionDock` 激活时，让 `MessageQueue` 默认折叠为单行摘要条（显示 `2 条排队 · 展开`），仅在用户手动展开时分配可见高度并自动滚入视图（或为 `.composer-docks` 溢出现象补充底缘微渐变遮罩提示可滚动）。

---

### 🟡 P2 级体验与一线审美精修建议

1. **[P2-1 · Squad E] `BrowserPanel` 同屏重复 3 个实心红 `停止控制 (Stop)` 按钮 + 3 行堆叠地址工具栏**（`07a-inspector-browser-light/dark.png`）：建议当 `inspectorOpen && inspectorTab === 'browser'` 时静默抑制 Composer 上方的 `BrowserHandoffDock` 并取消画布内冗余悬浮红钮，全屏只保留 1 个高克制停止控制入口；将 `< > ↻` 与地址栏合并为更紧凑的两行结构。
2. **[P2-2 · Squad E] `Modal` 顶部关闭按钮 `dialog-close` 尺寸偏大（44×44px 蓝聚焦框）**（`08b-modal-workspace-dark.png`、`09a/b/c/d-settings-*.png`）：[`dialog-header.css#L11-L12`](../pilot-web/frontend/src/components/dialog-header.css#L11-L12) 桌面端使用 `var(--control-lg)` (36px) 叠加 `outline-offset: 2px` 显得笨重；建议桌面端收敛为 `var(--control-sm)` (28px，与 `.inspector-close-btn` 对齐) 并将弹窗初始焦点落于内容区或首输入控件。
3. **[P2-3 · Squad C] `390px` 移动端保留悬浮 `ThreadNavigator` 书签图标 + 工具叙事行 `rg_search` 未汉化**（`10b-mobile-390-*.png`、`02-active-thread-live-*.png`）：建议窄屏下隐藏左缘孤立悬浮书签按钮（收入顶栏更多菜单）；在工具元信息映射中补充 `rg_search → 搜索`。
4. **[P2-4 · Squad C/D/E] 细节精修四则**：
   - `05-composer-docks`：附件区图片缩略图（44px）与文件胶囊（32px）改 `align-items: center` 垂直居中对齐；
   - `10a-compact-1024`：纵排 `ChangesPanel` 空态提示「点击左侧改动文件」与实际文件位于上方不符，改为「选择改动文件可查看逐行差异与批注」；
   - `06b-inspector-preview`：预览工具栏 7 枚按钮在默认宽度下折成不齐两行，建议低频项收进 `…` 菜单保持单行利落；
   - `03a-rich-md-sandbox`：Markdown 表格解析器对单元格内转义管道符 `\|` 会误拆列，建议按 GFM 规范支持 `\|` 转义。

---

## 四、跨平台验证范围与复跑方式

- **本机实机验证（macOS arm64）**：
  - 真实 Google Chrome / Chromium（Headless）：完整覆盖 10 大核心场景 × 亮/暗双主题 × `1440×900` / `1024×768` / `390×844` 共 34 张高清截图 + 60fps 流式推流帧耗时实测；
  - 真实 Electron 桌面窗（`pilot-desktop/node_modules/electron`）：实测 `1440×900` Dark & Light 共 2 张高清截图，并验证 `html[data-desktop-chrome="darwin"]` 顶部 78px 红绿灯安全区准确避让。
- **跨平台静态与脚本兼容核验（Windows / Linux）**：
  - `workbench-shell.css` 已显式覆盖 `data-desktop-chrome="darwin"`（左侧 78px/70px 安全区）与 `data-desktop-chrome="win32"`（右侧 140px 窗口按钮安全区）；
  - `visual-director-audit.mjs` 使用 `os.tmpdir()` / `path.join` 与跨平台 `browserOptions()` / `electronBinary()` 解析，不硬编码不可移植路径。Windows 与 Linux 真机像素渲染待在对应平台环境复跑确认。
- **一键复跑命令**（各小队修复 P0/P1 后立即执行）：
  ```bash
  cd pilot-web/frontend && node scripts/visual-director-audit.mjs
  ```
  执行后将在 `/tmp/pilot-wave4-visual-qa/`（Windows 为 `%TEMP%\pilot-wave4-visual-qa\`）产出全部 36 张最新高清 PNG 与结构化 `audit-report.json`。
