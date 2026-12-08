---
name: interactive-canvas
description: 当需要编写纯自包含、无外链、深浅色自适应的可交互 HTML/SVG/Canvas 图解或演示组件时使用。
command: /canvas
argument-hint: "[要图解的概念、流程架构、算法演示或交互面板主题]"
allowed-tools: read_file, create_file, edit_file, run_command, publish_artifact
---

# 可交互 HTML / SVG / Canvas 图解与演示组件规范

核心目标：交付清晰、美观、零外部依赖、可在 Pilot 原生安全沙箱画布与多端稳定渲染的可交互可视化组件，用直觉画面讲透复杂机制。

## 1. 硬性工程约束（沙箱兼容底线）
- **100% 纯自包含、零外链依赖**：所有 HTML、CSS、SVG、Canvas JS 必须内联在单一文件/代码块中；**严禁引入任何外网 CDN（Tailwind/D3/Chart.js/Three.js/Google Fonts 等）或外部图片链接**，确保离线与受限 iframe 沙箱下永不白屏。
- **响应式与高分屏渲染**：
  - 容器采用流式布局（`max-width: 100%`，`box-sizing: border-box`），无固定超宽像素，避免在窄栏产生水平滚动条。
  - SVG 必设 `viewBox` 与 `width="100%"`；`<canvas>` 必按 `window.devicePixelRatio` 缩放物理缓冲并配合 `ResizeObserver` / `resize` 重绘，杜绝高分屏模糊。
- **深浅色双主题自适应**：
  - 声明 `:root { color-scheme: light dark; }` 并使用语义 CSS 变量（`--bg`、`--surface`、`--text`、`--muted`、`--border`、`--accent`）；
  - 同时响应 `@media (prefers-color-scheme: dark)` 与宿主主题类/属性（如 `[data-theme="dark"]`），Canvas 绘制每帧从 `getComputedStyle(document.documentElement)` 动态读取颜色变量，确保深浅背景下对比度均 ≥ 4.5:1。

## 2. 按载体精准选型与渲染对齐
- **静态架构/原理/几何图解（首选 ```` ```svg ```` 或 `.svg` 文件）**：
  - 必须完整闭合 `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 W H">...</svg>`；
  - 严格 XML 合法（转义 `&amp;`/`&lt;`/`&gt;`，禁用 `&nbsp;`）；**不依赖 `<style>` 块与外部 CSS class**，样式全部用 SVG 呈现属性或行内 `style` 写出，确保清洗器过滤 `<style>` 后依然完美显示。
- **标准流程/时序/状态图（首选 ```` ```mermaid ````）**：
  - 节点含括号、冒号或中文标点时使用双引号包裹，不混写 HTML 标签。
- **交互演示与动态可视化组件（完整 ```` ```html ```` 或独立 `.html`/`.htm` 文件）**：
  - 必须以完整 `<!DOCTYPE html>...</html>` 闭合，控制条紧凑实用（如步骤切换、参数滑块、播放/暂停、悬停高亮提示、重置按钮）；
  - **优雅降级**：在 `<canvas>` / 交互区提供清晰标题、图例与 `<noscript>` 或语义初始画面，保证即便在禁脚本静态预览模式下也能看懂核心结构；
  - 动画严格控制帧率与生命周期（无操作时停止空转 `requestAnimationFrame`），文本精炼不遮挡画布主体。

## 3. 旗舰 Canvas / 交互成果交付闭环
- **短图解或轻交互片段**：可直接输出完整闭合的 ```` ```html ```` / ```` ```svg ```` 代码围栏，由对话流沙箱画布直接内联渲染。
- **独立 `.html` / `.htm` / `.svg` 文件交付**：
  - 落盘写入工作区后，如需要检验脚本或标记结构，**只允许使用瞬时退出的静态检查命令**（如一次性脚本语法解析或 XML 闭合校验），**严禁启动任何常驻静态文件服务器或后台预览服务进程挂死会话，也无需拉起外部浏览器打开本地端口**。
  - 检查通过后，**立即调用 `publish_artifact` 登记为交互成果**（支持 `.html`/`.htm`/`.svg`），由 Pilot 原生沙箱画布与内联成果卡片直接高保真呈现、支持全屏与源码切换。
- 正文配以简短文字说明核心概念与可交互操作项，不与画面内容重复，也不回贴大段源码。
