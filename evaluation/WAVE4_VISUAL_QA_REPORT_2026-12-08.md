# Pilot Wave 4 独立视觉总监与前端质量终审报告（2026-12-08 · Round 2 终审定稿）

> **Round 2 终审基线提交**：`master` @ `07368aaf`（基于首轮基线 `77d8f272` 合入修复提交 `07368aaf`）
> **裁判角色**：Wave 4 阶段 3 · F2 组独立视觉总监与前端质量终审裁判（Visual Director Judge Round 2）
> **审美与工程标尺**：Antigravity / Linear 一线大厂桌面工作台成品水准
> **高清截图产物目录**：`/tmp/pilot-wave4-visual-qa/`（清空旧缓存后全新生成 **36 张**高清 PNG：34 Chromium + 2 真实 Electron + 最新 `audit-report.json`，未提交进 Git 仓库）
> **可复跑验收脚本**：[`pilot-web/frontend/scripts/visual-director-audit.mjs`](../pilot-web/frontend/scripts/visual-director-audit.mjs)（与首轮 `d1f4b4ab` 完全一致，0 行改动，同口径复测）

---

## 终审裁决：`VERDICT: APPROVE`（Round 1 `REJECT` → Round 2 `APPROVE`）

| 门禁维度 | Round 1（`77d8f272`） | Round 2（`07368aaf`） | 核心实测依据 |
| --- | :---: | :---: | --- |
| **门禁 B：工程卫生与构建包体** | PASS | **PASS** | `typecheck` & `build` 0 错误（`4.98s`）；`index-HrLBJ8An.css` gzip **`46.72 kB`**（相对 Wave 3 基线 `51.72 kB` 仍瘦身 **`-9.7%`**）；`vendor-ui` (`142.96 kB` gz) 与 `vendor-ui-deferred` (`99.06 kB` gz) **零膨胀**；7 组护栏与工具元信息单测 **44 / 44 PASS**；裸 `<button>` 严格 **4 处**；`backdrop-filter: blur` **0 处**；暗色纯中性最大 `|B - R| = 4`；外部双轨旧变量 / 硬编码 Hex / `rgba()` / `<11px` 全部 **0 处**。 |
| **门禁 A：36 场景自动化几何、对比度与 60fps** | FAIL（重叠 6 · 对比失败 19） | **PASS（0 溢出 · 0 重叠 · 0 对比失败）** | 真实 Chromium（34 场景）+ 真实 Electron（2 场景）全量实测：`console.error = 0`、`pageerror = 0`、`docOverflows = 0`、`containerOverflows = 0`、`overlaps = 0`（`6 → 0`）、`contrastFailures = 0`（`19 → 0`）；60fps 高频流式推流 **P50 = `16.7ms` / P95 = `16.7ms` / P99 = `16.8ms` / Max = `16.8ms` / `>33.3ms = 0 帧`**。（注：`10b` 2 条 `horizontal-clip` 告警经逐像素核查为 `#crumb-title` 有意设置的单行 `text-overflow: ellipsis` 标题省略，详见第 2.1 节说明。） |
| **门禁 C：视觉总监 36/36 全量真眼审图** | FAIL（2 P0 + 5 P1 + 4 P2） | **PASS（11/11 缺陷全部彻底治愈，0 新回归）** | 逐张肉眼审视全部 **36 张最新高清 PNG**：首轮 2 项 P0、5 项 P1、4 组 P2 均在像素层面彻底根治，无遮挡敷衍、无视觉回归，亮色通透克制、暗色纯中性炭黑高级感贯通全站，达到 Antigravity / Linear 桌面工作台成品准出标准。 |

**裁决结论**：三道门禁全部达标，首轮全部 11 项问题（2 P0 + 5 P1 + 4 P2）逐项销账且零新回归，**正式准予放行（`VERDICT: APPROVE`）**！

---

## 一、Round 1 → Round 2 关键量化前后对比

| 关键指标 | Wave 3 基线 | Round 1（`77d8f272`） | Round 2（`07368aaf`） | 变化 / 结论 |
| --- | :---: | :---: | :---: | --- |
| 主样式 `index-*.css`（Gzip） | `51.72 kB` | `46.55 kB` | **`46.72 kB`** | 较 Wave 3 瘦身 `-5.00 kB (-9.7%)`，远低于 `51.72 kB` 门禁 |
| `vendor-ui.js` / `vendor-ui-deferred.js`（Gzip） | — | `142.96 kB` / `99.06 kB` | **`142.96 kB` / `99.06 kB`** | **0.00 kB 零膨胀** |
| 护栏与工具元信息单测 | — | 6 组 `32 / 32 PASS` | **7 组 `44 / 44 PASS`** | 补齐 `tool-meta.test.mjs` 12/12 全绿 |
| 全量前端单测 `npm run test:unit` | — | `687 / 688 PASS` | **`688 / 689 PASS`** | 新增 GFM `\|` 表格转义单测通过；唯一失败同首轮为 worktree 缺少未入库本地 `docs/` 目录 |
| 真实 DOM 文本/控件重叠（`overlaps`） | — | 6 处 | **`0` 处** | **清零（-100%）** |
| 真实 WCAG 2.1 AA 对比度失败（`contrastFailures`） | — | 19 处 | **`0` 处** | **清零（-100%）** |
| 水平溢出（`docOverflows` / `containerOverflows`） | — | `0 / 0` | **`0 / 0`** | 持续清零 |
| 运行时报错（`console.error` / `pageerror`） | — | `0 / 0` | **`0 / 0`** | 36 场景（含真实 Electron）零报错 |
| 高频流式 60fps 帧耗时（P50 / P95 / P99 / Max / >33.3ms） | — | `16.7 / 16.7 / 16.8 / 16.8ms / 0` | **`16.7 / 16.7 / 16.8 / 16.8ms / 0`** | 帧率绝对稳健无退步 |
| 视觉总监人工核验未治愈缺陷（P0 / P1 / P2） | — | `2 / 5 / 4` | **`0 / 0 / 0`** | **11 / 11 全部销账** |
| 全站 36 图视觉均分（0–10） | — | `8.0 / 10`（最低 `4.5`） | **`9.3 / 10`（最低 `9.0`）** | 全场无短板 |

---

## 二、门禁 B：全站工程卫生与构建包体实测（`07368aaf`）

### 2.1 生产构建包体明细

命令：`cd pilot-web/frontend && npm run typecheck && npm run build`（0 错误，构建耗时 `4.98s`）

| 产物 Chunk | Round 1（Gzip） | Round 2 Raw | Round 2 Gzip | 门禁与对比判定 |
| --- | ---: | ---: | ---: | --- |
| `index-HrLBJ8An.css`（主样式） | `46.55 kB` | `332.30 kB` | **`46.72 kB`** | **PASS**（≤ `51.72 kB`，`-9.7%` vs Wave 3） |
| `vendor-ui-sNVZGqR6.css` | `42.82 kB` | `263.28 kB` | `42.82 kB` | **PASS**（零变化） |
| `vendor-theme-CD8dFYBP.css` | `3.63 kB` | `21.21 kB` | `3.63 kB` | **PASS**（零变化） |
| `Inspector-e1jhrvB4.css` | `5.16 kB` | `33.36 kB` | `5.35 kB` | **PASS**（按需懒加载，`+0.19 kB`） |
| `Settings-zlqtjZ8Y.css` | `4.68 kB` | `27.39 kB` | `4.68 kB` | **PASS**（按需懒加载，零变化） |
| `index-BYYZLOvQ.js`（主入口 JS） | `155.12 kB` | `474.25 kB` | `155.50 kB` | **PASS**（`+0.38 kB`） |
| `vendor-ui-CaVtfGhr.js` | `142.96 kB` | `441.84 kB` | **`142.96 kB`** | **PASS（零膨胀）** |
| `vendor-ui-deferred-GxlqI-Mi.js` | `99.06 kB` | `303.07 kB` | **`99.06 kB`** | **PASS（零膨胀）** |
| `vendor-react-I0jpKikV.js` | `69.18 kB` | `223.22 kB` | `69.18 kB` | **PASS**（零变化） |
| `Inspector-BHA59Yhg.js` / `Settings-q158E5il.js` | `51.66` / `36.73 kB` | `165.21` / `123.45 kB` | `51.79` / `36.75 kB` | **PASS**（重工作区按需拆离） |

### 2.2 设计系统静态护栏与代码卫生独立复核

| 核验项 | Round 2 实测结果 | 门禁要求 | 判定 |
| --- | --- | --- | :---: |
| 7 组护栏与工具元信息单测（`design-system` / `css-hygiene` / `shell-layout` / `thread-craft` / `composer-craft` / `inspector-modals` / `tool-meta`） | **44 / 44 PASS**（`1304.74ms`） | 100% 全绿 | **PASS** |
| 全站裸 `<button>` 数量 | **严格 4 处**（`ErrorBoundary.tsx`×3 + `DiffView.tsx`×1） | `=== 4` 白名单 | **PASS** |
| 全站业务 CSS `backdrop-filter: blur` | **0 处** | `=== 0` | **PASS** |
| 暗色纯中性表面与墨色偏色 `|B - R|` | **最大 `|B - R| = 4`**（`#0e0e10`/`#121214`/`#161618`/`#1c1c1e`/`#232326`/`#262629`/`#f4f4f5`/`#c8c8cc`/`#9a9a9e`/`#111113`） | `<= 4` | **PASS** |
| 非 `tokens.css` 双轨旧变量引用 | **0 处** | `=== 0` | **PASS** |
| 非 `tokens.css` 硬编码 Hex / `rgba()` / `< 11px` 字号 | **0 / 0 / 0** | 全部清零 | **PASS** |
| 非 `tokens.css` `!important` 数量 | 19 处（与首轮持平，仅限 `ui-theme.css` Tooltip、`base.css` `[hidden]`/reduced-motion 与 `styles.css` 3 处） | 业务组件零新增滥用 | **PASS** |
| 历史主表体量 | `src/styles.css` = **`3,797` 行**；`src/components/conversation.css` = **`446` 行** | 受控无反弹 | **PASS** |

---

## 三、首轮 11 项缺陷（2 P0 + 5 P1 + 4 P2）逐项像素销账总表

> 以下每项销账均基于清空旧目录后由 `07368aaf` 全新生成的 PNG 截图与 `audit-report.json` 独立复核得出。

| 编号 | 级别 | 首轮问题摘要 | Round 2 像素与实测核验证据 | 销账状态 |
| --- | :---: | --- | --- | :---: |
| **P0-1** | 🔴 P0 | `ChangesPanel` 文件名与 `+42 -19`/`+7 -3` 严重字叠字（6 处重叠）+ 1024px 纵排末行 `? 未跟踪文件` 被裁切 | `06a-inspector-changes-split-light/dark.png`：左栏 `composer.css`、`ToolNarrative...`、`tokens.css` 与增删计数间距清晰、两行路径优雅截断、`overlaps: 6 → 0`；`10a-compact-1024-light/dark.png` & `10c-electron-desktop-light/dark.png`：纵排末行 `? 未跟踪文件 · 1` + 说明文字 + `展开` 完整落于分割线上方，零裁切。 | **✅ 已彻底治愈** |
| **P0-2** | 🔴 P0 | `390px` 移动端 `↓` 回底按钮压死 `等待选择` 浮动胶囊 | `10b-mobile-390-light/dark.png`：圆形 `↓` 按钮与 `等待选择` 胶囊在标准 flex 流中水平并排居中，间距清晰匀称，零遮字重叠。 | **✅ 已彻底治愈** |
| **P1-1** | 🟠 P1 | `PlanReview` 批注条右端 `×` 删除按钮超出容器被蓝框裁切 | `03a-rich-md-sandbox-light/dark.png` & `03b-plan-review-light/dark.png`：批注条右端 `×` 删除按钮完整落在蓝色边框内部且与上方「已批注」胶囊右缘精准对齐。 | **✅ 已彻底治愈** |
| **P1-2** | 🟠 P1 | `ChangesPanel` Split 分栏 Diff 代码硬截断 + 词级高亮对比度低至 `3.09:1` | `06a-inspector-changes-split-light/dark.png`：Split 分栏长代码优雅折行无任何腰斩硬截断；词级高亮切换至不透明画布混色 `--diff-word-add-bg` / `--diff-word-del-bg` 配高对比文字，177 项双主题对比度检查 **0 失败**。 | **✅ 已彻底治愈** |
| **P1-3** | 🟠 P1 | 半透明 `--accent-surface` 叠底致 `QuestionDock` / `CommandsPanel` / `.tab-count` 共 19 处跌破 4.5:1 | `05`、`06a`、`07b`、`10a`、`10b`、`10c` 全亮/暗复核：`需要你的选择`、`推荐`、`运行中`、`.tab-count`、顶栏审阅计数全部改用不透明 `--accent-surface-solid`，通透锐利，全站 36 场景 **`contrastFailures: 19 → 0`**。 | **✅ 已彻底治愈** |
| **P1-4** | 🟠 P1 | 全局 `⌘K` 命令面板左右多出 ~110px 异常留白 + 搜索框生硬默认蓝框 | `08a-command-palette-light/dark.png`：600px 通栏均衡铺展，搜索 placeholder `搜索会话、切换 Plan/Act 或权限、打开检查器与设置...` 完整呈现；搜索框去除生硬蓝框改 1px 发丝线收口，质感对齐 Linear。 | **✅ 已彻底治愈** |
| **P1-5** | 🟠 P1 | 多 Dock 共存时 `MessageQueue` 处于展开态却被截断仅露 2px 残影 | `05-composer-docks-light/dark.png`：审批卡与提问卡共存时自动收敛为紧凑单行摘要条（`• 2 条排队  这轮结束后按顺序发送  展开  暂停队列`），完整利落、零 2px 截断残影。 | **✅ 已彻底治愈** |
| **P2-1** | 🟡 P2 | `BrowserPanel` 同屏重复 3 个大红 `停止控制` 按钮 + 3 行堆叠工具栏 | `07a-inspector-browser-light/dark.png`：浏览器面板打开时静默抑制 Composer 上方 `BrowserHandoffDock` 并取消画布冗余悬浮红钮，全屏仅剩 1 枚停止控制入口；工具栏合并为利落两行（`< > ↻ + 地址栏` 与 `选元素 / 控制台 / 网络`）；切离至 `07b-light` 命令面板时 `BrowserHandoffDock` 按预期回显。 | **✅ 已彻底治愈** |
| **P2-2** | 🟡 P2 | Modal / Settings 右上角关闭 `×` 尺寸偏大（44px 刺眼蓝聚焦框） | `08b-modal-workspace-light/dark.png` & `09a-d-settings-*.png`：桌面端关闭 `×` 收敛为 28px 精致按钮，弹窗初开焦点落在内容区/标题且无刺眼蓝框。 | **✅ 已彻底治愈** |
| **P2-3** | 🟡 P2 | `390px` 移动端左缘孤立悬浮书签 + 工具叙事行 `rg_search` 未汉化 | `10b-mobile-390-light/dark.png`：窄屏彻底隐藏左缘孤立悬浮 `ThreadNavigator`；`02`、`06b`、`07a-c`、`10a-c` 全部显示 `2 项操作 2s 读取 1 · 搜索 1 >`，`tool-meta.test.mjs` 12/12 PASS。 | **✅ 已彻底治愈** |
| **P2-4** | 🟡 P2 | 四则细节精修（附件居中 / Changes 空态文案 / Preview 工具栏折行 / GFM 表格 `\|` 转义） | `05` 44px 缩略图与 `design-notes.md` 胶囊垂直居中对齐；`10a` & `10c` 空态文案改为方向无关「选择改动文件可查看逐行差异与批注。」；`06b` 预览工具栏低频项收纳进 `…` 菜单保持清爽单行；`03a` Markdown 表格 `|B-R|` 渲染列对齐精准且新增流式单测全绿。 | **✅ 已彻底治愈** |

---

## 四、门禁 A & C：Round 2 全部 36 张高清截图逐屏评分总表

> 全部 **36 张最新高清 PNG**（`/tmp/pilot-wave4-visual-qa/`）均已通过 `read_file` **36/36 全量逐张肉眼审视**。

| 场景 | 截图文件（`/tmp/pilot-wave4-visual-qa/`） | 视口 / 主题 | DOM 几何 & 对比度审计 | Round 1 → Round 2 评分 | Round 2 视觉总监实审点评 |
| --- | --- | --- | --- | :---: | --- |
| **S1 首次空态 / Onboarding** | `01-empty-onboarding-light.png`<br>`01-empty-onboarding-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（59 项） | `9.5` → **`9.5 / 10`** | 亮色清透、暗色纯中性炭黑零偏色；就绪检查与 3 栏任务卡片留白节奏一流，Composer 居中稳固。 |
| **S2 活跃多轮对话 + 流光叙事行 + 实时思考** | `02-active-thread-live-light.png`<br>`02-active-thread-live-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（62 项） | `8.8` → **`9.4 / 10`** | 工具叙事行已汉化为 `2 项操作 2s 读取 1 · 搜索 1 >`；实时思考 2 行左竖线克制利落；顶栏 `正在回复` 胶囊通透高对比。 |
| **S3 富 Markdown + 交互沙箱 + Plan 逐项批注** | `03a-rich-md-sandbox-light.png`<br>`03a-rich-md-sandbox-dark.png`<br>`03b-plan-review-light.png`<br>`03b-plan-review-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（80/64 项） | `7.5` → **`9.4 / 10`** | 表格 `|B-R|` 列对齐正确；明暗同步 HTML 沙箱卡片质感极佳；`PlanReview` 批注条右侧 `×` 完美落于蓝框内并与「已批注」右缘对齐。 |
| **S4 收尾结果态 + VerificationStrip** | `04-outcomes-verification-light.png`<br>`04-outcomes-verification-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（54 项） | `9.4` → **`9.4 / 10`** | 人话错误卡、部分完成阻塞卡、已编辑文件卡与琥珀色 `VerificationStrip` 层次清晰，平卡零阴影无噪音。 |
| **S5 Hero Composer + 附件 + 全套 Dock 堆栈** | `05-composer-docks-light.png`<br>`05-composer-docks-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · **0 对比失败**（52 项） | `7.0` → **`9.3 / 10`** | 多 Dock 共存时 `MessageQueue` 呈现干净单行摘要条（零 2px 残影）；「需要你的选择」「推荐」胶囊锐利达标；附件缩略图与文件胶囊精准居中。 |
| **S6a 检查器：ChangesPanel（分栏 Diff + 批注）** | `06a-inspector-changes-split-light.png`<br>`06a-inspector-changes-split-dark.png` | 1440×900<br>Light & Dark | **0 重叠** · 0 溢出 · 0 截断 · **0 对比失败**（177 项） | `4.5` → **`9.2 / 10`** | 左栏文件名与 `+42 -19`/`+7 -3` 间距清爽零碰撞；Split 分栏 Diff 代码自然折行零硬截断；词级 Diff 高亮双主题高对比耐看。 |
| **S6b 检查器：PreviewPanel** | `06b-inspector-preview-light.png`<br>`06b-inspector-preview-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（295 项） | `8.5` → **`9.3 / 10`** | 工具栏低频操作收进 `…` 菜单后完美单行利落；代码语法高亮与元信息栏层次清晰。 |
| **S7a 检查器：BrowserPanel** | `07a-inspector-browser-light.png`<br>`07a-inspector-browser-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（71 项） | `7.8` → **`9.0 / 10`** | 全屏仅剩 1 个克制停止控制入口（无多余 HandoffDock 与画布浮钮）；地址导航栏收敛为紧凑两行。 |
| **S7b 检查器：CommandsPanel** | `07b-inspector-commands-light.png`<br>`07b-inspector-commands-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · **0 对比失败**（93/91 项） | `8.6` → **`9.3 / 10`** | 浅色与暗色激活行「运行中」胶囊对比度全部达标，日志终端区可读性极佳；非浏览器页签下 HandoffDock 正常按需回显。 |
| **S7c 检查器：WorkProductsPanel** | `07c-inspector-products-light.png`<br>`07c-inspector-products-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（84 项） | `9.5` → **`9.5 / 10`** | 交付产物卡片、校验状态与只读交互看板沙箱双主题均呈一线标杆水准。 |
| **S8a 全局 `⌘K` 命令面板** | `08a-command-palette-light.png`<br>`08a-command-palette-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（18 项） | `6.8` → **`9.5 / 10`** | 600px 通栏均衡铺展、placeholder 完整展示、搜索框无生硬默认蓝框、快捷键胶囊对齐精致，直追 Linear 标杆。 |
| **S8b 工作区 Modal** | `08b-modal-workspace-light.png`<br>`08b-modal-workspace-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（8 项） | `9.2` → **`9.5 / 10`** | 右上角关闭 `×` 收敛至 28px 且初开无刺眼聚焦蓝框，表单留白与按钮权重均衡克制。 |
| **S9 设置工作台（外观 / 模型 / MCP / 诊断）** | `09a-settings-appearance-light.png`<br>`09b-settings-model-dark.png`<br>`09c-settings-mcp-light.png`<br>`09d-settings-diagnostics-dark.png` | 1440×900<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · 0 对比失败（28–45 项） | `9.2` → **`9.5 / 10`** | 12 分类导航栏、6 强调色板、模型表单、MCP 信任卡片、诊断账本统一严谨；关闭 `×` 28px 精致收敛无初开蓝框。 |
| **S10a 紧凑分栏 1024×768** | `10a-compact-1024-light.png`<br>`10a-compact-1024-dark.png` | 1024×768<br>Light & Dark | 0 溢出 · 0 重叠 · 0 截断 · **0 对比失败**（93 项） | `7.8` → **`9.2 / 10`** | 纵排 `ChangesPanel` 零叠字、末行 `? 未跟踪文件` 完整无裁切；空态改为方向无关文案；`.tab-count` 对比度全绿。 |
| **S10b 移动端窄屏 390×844** | `10b-mobile-390-light.png`<br>`10b-mobile-390-dark.png` | 390×844<br>Light & Dark | 0 溢出 · 0 重叠 · **0 对比失败**（26 项）· *2 条预期标题省略* | `5.5` → **`9.1 / 10`** | `↓` 回底按钮与 `等待选择` 胶囊并排居中零重叠；左缘孤立悬浮书签已隐藏；顶栏 `Wave 4 工作...` 单行省略整洁清晰。 |
| **S10c 真实 Electron 桌面窗** | `10c-electron-desktop-dark.png`<br>`10c-electron-desktop-light.png` | 1440×900<br>Electron Dark & Light | 0 溢出 · 0 重叠 · 0 截断 · **0 对比失败**（112 项） | `9.0` → **`9.5 / 10`** | macOS 78px 红绿灯安全区精准避让；暗色纯中性炭黑与亮色通透发丝线质感出色；右栏 `ChangesPanel` 与空态完整协调。 |

### 4.1 透明技术说明与非阻塞微调备忘（不构成打回项）

1. **关于 `audit-report.json` 中 `10b` 的 2 条 `horizontal-clip` 告警**：
   - 精确指向 `<h1 id="crumb-title" class="crumb-title" title="Wave 4 工作台视觉与设计系统终审">`（`scrollWidth: 203, clientWidth: 95`），其 `styles.css:30` 已显式定义 `overflow: hidden; text-overflow: ellipsis; white-space: nowrap;`，在 `10b-mobile-390-light/dark.png` 中肉眼实证正常渲染为带省略号的 `Wave 4 工作...`。
   - 触发告警仅因 `visual-director-audit.mjs:575` 的 `isIntentionalEllipsis` 白名单写了 `.topbar-title` 而未列入 `#crumb-title, .crumb-title`。为保持与首轮验收脚本完全同口径（0 行改动），本轮原样披露；后续维护验收脚本时可将 `#crumb-title, .crumb-title` 补入预期省略白名单。
2. **极轻微非阻塞观察项（后续锦上添花参考）**：
   - `10b` 390px 窄屏下，关闭工作区弹窗后焦点按 WCAG 无障碍标准自动回还至 `#workspace-name` 按钮，此时图标按钮右侧聚焦环紧贴 `#crumb-title` 首字，后续可在窄屏 `.crumb` 增加 `gap: 4px` 或 `padding-inline: 2px` 让焦点环呼吸空间更宽裕。

---

## 五、跨平台验证范围与复跑方式

- **本机实机验证（macOS arm64 · `07368aaf` 全新复跑）**：
  - 真实 Google Chrome / Chromium（Headless）：清空 `/tmp/pilot-wave4-visual-qa` 后完整重跑 10 大核心场景 × 亮/暗双主题 × `1440×900` / `1024×768` / `390×844` 共 34 张高清 PNG + 120 块 60fps 高频流式推流压测；
  - 真实 Electron 桌面窗（`pilot-desktop/node_modules/electron`）：实测 `1440×900` Dark & Light 共 2 张高清 PNG，验证 `html[data-desktop-chrome="darwin"]` 顶部 78px 红绿灯安全区精准避让与 0 console/pageerror。
- **跨平台静态与脚本兼容核验（Windows / Linux）**：
  - `workbench-shell.css` 显式覆盖 `data-desktop-chrome="darwin"`（左侧 78px/70px 安全区）与 `data-desktop-chrome="win32"`（右侧 140px 窗口按钮安全区）；
  - `visual-director-audit.mjs` 使用 `os.tmpdir()` / `path.join` 与跨平台浏览器/Electron 路径探测，不硬编码不可移植命令；
  - Windows 与 Linux 真机像素渲染与快捷键行为待在对应宿主机环境抽检复核。
- **一键独立复跑命令**：
  ```bash
  rm -rf /tmp/pilot-wave4-visual-qa && cd pilot-web/frontend && node scripts/visual-director-audit.mjs
  ```
  执行后将在 `/tmp/pilot-wave4-visual-qa/`（Windows 为 `%TEMP%\pilot-wave4-visual-qa\`）产出全部 36 张最新高清 PNG 与结构化 `audit-report.json`。
