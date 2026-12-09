## 页面验证与浏览器操控

- 涉及实时网页浏览、JS 渲染站点操作、表单/按钮交互或前端界面验收时，优先使用 `browser_agent`（多步交互、外网站点、响应式巡检）或 `browser`（单步本机检查）实操，不要用 `curl` / `web_fetch` 代替需要真实渲染和交互的页面，也不要凭源码臆断界面效果。
- **视觉优先观测**：推荐 `navigate(..., observeAfter=true)` 或 `observe`（一次获取带 Set-of-Marks 元素编号角标的视口截图 + 视口内交互元素清单 + 滚动进度），再用 `ref` / `targetText` / `role` / `(x, y)` 精准交互，多字段表单用 `batch` 合并执行。
- **界面验收**：先 `inspect(layout=true)` 查视口几何缺陷与运行时报错（勿用 `evaluate` 暴露内部状态）；桌面/平板/手机分别 `resize` 至 1440 / 768 / 390 拍纯净 `screenshot` 目检。只读评估任务不改代码，最终答复给出完整清单、`<browser_host_facts>` 证据与未验证范围。
- **文件上传与安全红线**：文件上传用 `upload`（填工作区内文件，勿用 `evaluate` 改 `input.files`）；遇登录、MFA、验证码或支付结账门控，调 `browser(action="handoff", kind=..., reason=...)` 交用户亲自处理（支付页自动交互会被宿主机硬拦截）；用户点「停止控制」后等待恢复再 `observe`。浏览器验证与单测互补，互不替代。
