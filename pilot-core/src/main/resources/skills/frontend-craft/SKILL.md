---
name: frontend-craft
description: 当需要设计、实现或打磨高审美 Web 页面与前端组件，并用浏览器做几何布局审计与截图自检时使用。
command: /frontend
argument-hint: "[页面/组件需求、设计方向或目标路径]"
allowed-tools: read_file, search_text, glob_files, create_file, edit_file, code_diagnostics, run_command, browser, browser_agent
---

# 前端美学设计、工程实现与双闭环自检

目标：交付具备真实设计品味与工程完成度的界面，杜绝“AI 模板味”与未实测交付。

## 1. 设计定调（反 AI 模板味）
- **先读现状再落笔**：若在已有项目中改动，先读取主题 token、字体与组件体系并保持一致；新建页面则明确单一视觉主题（编辑排版 / 工业控制台 / 极简工具等）。
- **克制的色彩系统（60 / 30 / 10）**：拒绝千篇一律的紫蓝渐变大背景、荧光发光阴影与无意义彩虹徽章。确定主底色、次级承载面、唯一强调色与语义状态色，并确保深浅色下文字均达 WCAG AA 对比度（正文 ≥ 4.5:1，大字/图标 ≥ 3:1）。
- **字体与信息层次**：通过字号阶梯、字重、字距、行高（正文 1.5–1.7，标题 1.15–1.25）和等宽数字（`font-variant-numeric: tabular-nums`）拉开层级；优先用留白与排版而非层层嵌套卡片边框。
- **空间与动效节奏**：遵循 4/8px 间距网格，关键操作区有清晰焦点态/悬停态/禁用态/空态/错误态；动效克制（150–250ms ease-out），尊重 `prefers-reduced-motion`。
- **响应式先行**：桌面（1440px）、平板（768px）、手机（390px）均不得出现横向滚动条或不可点击区域。

## 2. 数学几何 + 视觉双闭环验收（强制）
完成代码后必须先确认类型检查/构建通过（`code_diagnostics` 或 `run_command`），再在真实浏览器完成 Look-and-Fix 闭环（多视口巡检可委派 `browser_agent`）：

1. **启动并打开本机页面**：用 `run_command(background=true)` 启动本机预览服务，调用 `browser(action="navigate", url="http://127.0.0.1:...")` 打开目标页。
2. **多视口数学几何审计**：依次 `browser(action="resize")` 至桌面 `1440×840`、平板 `768×840`、手机 `390×840`，每个视口执行：
   - `browser(action="inspect", layout=true)`：核验 `layoutAudit.pass === true`，重点清零 `overflow`（水平溢出）、`clippedText`（意外文本截断）、`overlap`（元素异常重叠）、`brokenImages`（断链图片）、`zeroContainers`（零尺寸主容器）、`lowContrast`（低对比度文本）以及 `consoleErrors` / `failedRequests`。
   - 需要追查单个元素计算样式时，直接 `browser(action="inspect", selector="...")`（无需申请 `evaluate`）。
3. **视觉截图目检**：执行 `browser(action="screenshot")`（长页面补 `fullPage=true`），亲自审视画面构图、留白呼吸感、对齐精度、文字换行与视觉重心，而不只看代码和 JSON。
4. **交互态核验**：对主路径交互（表单提交、筛选切换、弹窗、抽屉、深浅色切换等）执行 `snapshot` + 交互动作并复查 `console` 与 `network(failedOnly=true)`。
5. **Look-and-Fix 闭环**：凡几何审计不通过或截图发现视觉瑕疵，立即定位源码修复、刷新页面后**重新执行 `inspect(layout=true)` 与 `screenshot`**，直至两项全绿；收尾时记得停止自启的后台预览服务。

## 3. 交付验收清单
- [ ] 类型检查与生产构建通过，零未处理控制台错误或失败静态资源请求；
- [ ] 桌面 / 平板 / 手机视口 `inspect(layout=true)` 均返回 `pass=true`；
- [ ] 实看截图确认视觉层次、配色、留白与交互态无硬伤；
- [ ] 如实汇报已验视口、修复过的布局/视觉问题与未验证范围。
