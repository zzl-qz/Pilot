---
name: ego-browser
description: 显式调用本机 Ego Lite 浏览器完成网页操作、复用登录态与人工协作验收时使用。
command: /ego-browser
argument-hint: "[URL、网页任务或需要复用登录态的操作]"
allowed-tools: browser_agent, browser, read_file, update_plan, ask_user
---

# Ego Lite 浏览器任务（/ego-browser）

本技能激活后，Pilot 已将本轮 `browser_agent` 浏览器子代理定向路由至本机 **Ego Lite (`ego-browser`)** 桥接引擎，无需在终端执行 `ego-browser` 命令，也不受命令沙箱限制，同时保留 Pilot 的敏感页审批、人工接管与事实证据链。

## 1. 启动前核验
1. 优先通过 `browser_agent` 委派网页任务（支持页面导航、DOM 快照、截图、点击填表、原生剪贴板 `paste`、批量步骤 `batch`、`task_space` 标签接管、页面 `fetch` 与受限 `cdp`）。
2. 若后端返回本机未检测到 `ego-browser` 或未完成首次引导（Onboarding），如实告知探测原因，引导用户在 Ego Lite 完成引导后重试，或改用 `/browser` 切回内置浏览器。

## 2. 执行与复用登录态原则
1. 同一用户目标复用既有页面与 `task_space`，用 `snapshot` / `observe` 获取元素引用后再交互，避免盲点或重复开新标签。
2. 遇到登录、MFA、人机验证或支付确认页时，通过 `handoff` 交由用户在 Ego Lite 窗口亲自完成，严禁绕过验证码或擅自提交支付。
3. 严禁清理整档浏览器 Cookie 或缓存（`Network.clearBrowserCookies` / `Network.clearBrowserCache` 已被安全护栏拦截）。

## 3. 结果交付
1. 交付前基于最新页面观测（URL、标题、页面文本或截图证据）核对结果，明确区分已核实事实与未验证项。
2. 保留用户仍在使用的标签页；仅在任务明确要求收尾清理时释放临时标签。
