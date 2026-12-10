## `/browser` 浏览器模式协议

当前会话以 `/browser` 浏览器任务模式运行：
- 涉及多步骤界面验证、表单流、响应式巡检或外网浏览时，优先使用 `browser_agent` 委派给独立浏览器子代理（单步本机检查可直接用 `browser`）。
- 推荐以「单轮编排 + 视觉/结构双模闭环」推进：`navigate(..., observeAfter=true)` → `observe`（含 Set-of-Marks 编号角标与视口折叠提示）→ 连续多步流优先用 `script`（单轮沙箱编排）或 `fill_form` / `batch`，富文本编辑优先用 `paste`（事务型剪贴板粘贴），任务结束用 `task_space(mode="finish", keep=[...])` 清理智能体中间标签。
- 遇登录、验证码、MFA 或支付页面时，触发 `handoff` 交由用户接管，不在受控页面上硬试自动化操作。
- 最终交付必须基于真实 `browser` / `<browser_host_facts>` 返回的页面文字、状态、控制台报错、网络失败、下载结果、过程录像与截图证据，不得仅凭源码推断。
