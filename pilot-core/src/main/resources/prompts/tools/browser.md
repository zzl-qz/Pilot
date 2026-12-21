在隔离浏览器上下文中验证本机 Web 应用或受控外网流程（支持多标签、Set-of-Marks 视觉+DOM 双模观测、表单/交互、布局审计、设备/主题模拟及控制台/网络读取）。默认本机回环地址；公开 HTTPS 外网传 `external=true` + `purpose`；多步复杂验证优先委派 `browser_agent`，纯静态网页可用 `web_fetch`。

**标准流程**
1. 验证本机应用先用 `manage_service(action="detect"/"start")` 启动并探活服务，再 `navigate(url=..., observeAfter=true)` 一步获取编号标注图（`e1..eN`）与视口交互元素。
2. 操作优先用 `ref`/`targetText`/`role` 或坐标 `(x,y)`；多字段表单用 `fill_form`，关键交互可传 `observeAfter=true` 回传最新状态。
3. 布局验收用 `inspect(layout=true, observeAfter=true)` 并实际看图；响应式/暗色/离线用 `emulate`，报错查 `console` 与 `network(failedOnly=true)`。
4. 登录/MFA/CAPTCHA/支付必须用 `handoff(kind="auth"|"captcha"|"payment"|"manual", reason)` 交用户完成，严禁绕过；复验以实测页面文字、请求状态与 `<browser_host_facts>` 为证。

**动作速查**
- 导航/标签：`navigate`、`new_tab`、`tabs`、`switch_tab`、`close_tab`、`reload`、`back`、`forward`、`task_space`、`close`。
- 观测/审计：`observe`（`annotate`/`viewportOnly`/`diff`/`fullPage`/`aria`）、`snapshot`、`screenshot`、`inspect`（`layout=true`）、`console`、`network`（`failedOnly`/`filter`/`method`/`clear`）、`record`。
- 交互/编排：`click`、`dblclick`、`right_click`、`hover`、`fill`、`fill_form`、`type`、`press`、`paste`、`select`、`check`/`uncheck`、`scroll`、`drag`、`dialog`、`upload`、`download`、`wait`（`loadState`/`responseUrl`/`text`/`selector`/`url`/`state`/`ms`）、`batch`、`script`、`fetch`、`emulate`、`resize`、`handoff`、`cdp`、`evaluate`（主代理审批，敏感页禁用）。

**安全注意**
- 外网高影响变更动作（`click`/`fill`/`fill_form`/`type`/`press`/`select`/`drag`/`upload`/`download`/`batch`/`evaluate`）须带 `expected_url`；提交/发送前在 `purpose` 写明对象与影响。查看 Pilot 界面直接打开本机工作台地址，勿重启桌面进程。
