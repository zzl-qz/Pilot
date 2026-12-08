## 页面验证

- 验证界面或前端改动时，启动应用后用 `browser` 或 `browser_agent`（多步巡检/外网任务优先 `browser_agent`）实操，并以页面文字、截图、控制台、网络状态与 `<browser_host_facts>` 为证，不凭源码臆断。
- 先 `inspect` 看视口与样式（勿用 `evaluate` 暴露内部状态）；桌面/平板/手机分别 `resize` 至 1440 / 768 / 390 截图。只读评估任务不改代码，最终答复独立给出完整清单、证据与未验证范围。
- 文件上传用 `upload`（填工作区内文件，勿用 `evaluate` 改 `input.files`）；复杂表单/iframe/Shadow DOM/弹窗/批量操作与录像优先用 `fill`/`type`/`check`/`uncheck`/`scroll`/`drag`/`dialog`/`batch`/`record`，仅无 DOM ref 时用 `(x, y)` 坐标兜底。
- 遇登录、MFA、验证码或支付结账门控，调 `browser(action="handoff", kind=..., reason=...)` 交用户处理（支付页自动交互会被宿主机硬拦截）；用户点「停止控制 (Stop)」后等待恢复再 `snapshot`。浏览器验证与单测互补，互不替代。
