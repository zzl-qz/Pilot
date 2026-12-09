---
name: a11y-polish
description: 当需要审计或打磨 Web 页面的语义 HTML、ARIA、键盘焦点、对比度、IME 与无障碍交互时使用。
command: /a11y
argument-hint: "[目标页面、前端组件路径或需要审计的交互流程]"
allowed-tools: read_file, search_text, glob_files, edit_file, code_diagnostics, run_command, browser, browser_agent
---

# 可访问性与交互细节审计打磨 SOP

核心原则：**原生语义优先于手写 ARIA，键盘与输入法体验与鼠标同等重要，所有修复必须源码审计 + 真实浏览器复验。**

## 1. 语义 HTML、表单反馈与 ARIA 契约
- **原生语义优先**：核查按钮、链接、表单输入、表格（带 `<th scope>`）与列表是否使用正确语义标签或项目统一的无障碍封装组件，消灭用 `div`/`span` 绑 `onClick` 却不可聚焦的假控件。
- **地标与标题层级**：核对 `<main>`、`<nav>`、`<aside>`、`<header>` 区域地标完整，标题层级（`h1`–`h6`）有序不跳级；所有表单控件均关联 `<label>` 或 `aria-label`。
- **ARIA 角色与状态同步**：核查弹窗（`dialog`/`aria-modal`）、菜单（`menu`）、标签页（`tablist`/`tab`/`tabpanel`）与折叠区的 `aria-expanded`、`aria-selected`、`aria-controls` 是否实时同步，所有纯图标按钮必有可访问名称。
- **表单校验与异步状态播报**：输入错误使用 `aria-invalid` 并通过 `aria-describedby` 关联具体纠错文案，加载态、保存成功与错误通知按紧急度配置 `aria-live="polite"` 或 `"assertive"`。

## 2. 键盘导航、焦点闭环与 IME 输入法兼容
- **全程无鼠标走通主路径**：核查 `Tab` / `Shift+Tab` 顺序符合视觉流；列表、菜单、标签页支持方向键与 `Home`/`End` 切换；禁用大于 0 的 `tabIndex`。
- **弹窗与抽屉焦点闭环**：打开浮层时焦点自动落入内部首个合理控件并限制在浮层内循环；按 `Escape` 或关闭后，**焦点准确交还给原触发元素**。
- **清晰焦点轮廓**：保留或增强 `:focus-visible` 焦点环，确保深浅主题下均清晰可辨；绝不无替代地直接隐藏 `outline`。
- **中文/日文 IME 兼容**：所有监听 `Enter`、`Escape` 或单键快捷操作的输入框必须检查 `event.isComposing`（兼顾 `keyCode === 229` 兜底），防止选词回车误触发提交或关闭。

## 3. 对比度、触控目标、缩放与减弱动效
- **WCAG AA 对比度**：深浅双主题下核验正文 ≥ 4.5:1、大字与关键图标/控件边界 ≥ 3:1，且绝不单独依靠颜色传达错误或状态，辅以图标或明确文案。
- **触控热区与放大可读**：交互点击/触控热区尽量 ≥ 32–44px（移动端 ≥ 44×44px），相邻高危按钮留足间距；核查窄视口或放大文字后无遮挡截断与意外横向滚动。
- **减弱动效适配**：所有过渡与位移动画响应 `@media (prefers-reduced-motion: reduce)`，减弱或关闭非必要动效。

## 4. 真实浏览器核验闭环
1. 启动或打开目标页面，调用 `browser(action="inspect", layout=true)` 核验 `lowContrast`、重叠与溢出问题，用 `browser(action="snapshot")` 检查可访问树角色与名称。
2. 实测键盘 Tab / 方向键 / Enter / Escape 闭环与深浅色切换（多页巡检可委派 `browser_agent`）；发现问题立即修源码并复验直至通过。

## 5. 交付检查清单
- [ ] 语义标签、地标、标题层级、表单错误关联与 ARIA 状态准确，纯图标按钮均有可访问名称；
- [ ] 全程键盘操作、弹窗焦点闭环、`:focus-visible` 与中文 IME 组合输入均已核验通过；
- [ ] 深浅主题对比度达 WCAG AA、触控目标合理、文字缩放不破版且支持 `prefers-reduced-motion`；
- [ ] 已给出按严重度排序的问题与修复清单，并如实注明未覆盖的读屏软件实机边界。
