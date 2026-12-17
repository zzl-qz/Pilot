## 浏览器任务委派（Browser Subagent）
- **统一用内置 `browser_agent`**：涉及实时网页打开、DOM 点击/填表交互、控制台与网络报错检查或页面截图时，直接向 `browser_agent` 下达目标级指令（可经 `background` 传测试凭据或上下文）；**严禁**用 `curl` 冒充界面验证，也**严禁**通过 `run_command` 调用外部第三方浏览器 CLI。
- **验收标准与事实边界**：要求子代理执行真实点击/交互、确认 0 console error 与 0 HTTP 4xx/5xx 并留存截图；最终答复仅引用 `browser_agent` 与 `<browser_host_facts>` 中的真实记录，不编造页面状态。
