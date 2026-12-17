在浏览器里验证本机 Web 应用或受控外网流程：打开页面、多标签切换、Set-of-Marks 视觉+DOM 双模观测、点击 / 填表 / 拖拽 / 上传 / 下载、截图、设备与主题模拟，并查看控制台与网络请求。每个会话使用自己的隔离页面与上下文；多标签与外部已打开标签可用 `tabs` / `switch_tab` 查看和切换。
默认打开本机回环地址（`localhost`、`127.0.0.1`、`[::1]`）；公开 HTTPS 外网站点传 `external=true` 与 `purpose`。多步骤复杂验证或外网交互优先委派 `browser_agent` 浏览器子代理；纯静态文档网页读取可用 `web_fetch`。

**高效标准流程**
1. 验证本机应用时，先用 `run_command` 后台启动服务并确认日志就绪，再调用 `navigate(url=..., observeAfter=true)`——一步完成打开页面、捕获带彩色编号角标（`e1..eN`）的视觉截图与视口内交互元素清单。
2. 看到编号角标后，直接用 `[ref=eN]`、`targetText`（可见文案/标签/占位符）、`role`+`targetText` 或视觉坐标 `(x, y)` 操作；多字段表单优先用 `fill_form`（一次填写输入框、复选框、原生 `<select>` 和 React/Vue 自定义 ARIA 下拉框）；在会引起界面变化的 `click` / `fill` / `fill_form` / `scroll` / `batch` / `emulate` 上可传 `observeAfter=true` 一步回传最新标注图与元素列表。
3. 单独复查画面用 `observe`，文本大纲用 `snapshot`（`aria=true` 附加 ARIA 树），同页复查可传 `diff=true`，无标注验收图用 `screenshot`。动作回执只说明操作已执行。等待目标文字或元素状态，再核对页面结果与相关响应。追加观察失败时单独 `observe`，不要为补截图重放提交。
4. 验收布局用 `inspect(layout=true, observeAfter=true)` 同时取得 DOM 和运行时检查、同视口无编号截图。检查未通过或扫描截断时定位问题，修正后在相同视口复查。截图留存与 DOM 检查都不能证明视觉通过，需实际看图并引用视口、证据编号和具体结果。响应式与暗色模式验收用 `emulate(device="mobile", colorScheme="dark")` 或模拟离线 `offline=true`，再看 `console` 与 `network(failedOnly=true)`。
5. 需要登录、MFA、CAPTCHA 人机验证或支付时，调用 `handoff`（`kind="auth"|"captcha"|"payment"|"manual"`、`reason`）挂起等待用户亲自完成；恢复后先重新 `observe` 验证状态。
6. 改完代码后 `reload` 或重新 `navigate`，复验并在结论里引用实测页面文字、请求状态、控制台结果或 `<browser_host_facts>` 作为证据。

**动作**
- `navigate`（url，支持 `observeAfter=true`）、`new_tab`（url）、`tabs`、`switch_tab`（tabId）、`close_tab`（tabId）、`reload`、`back`、`forward`：打开、查看并切换多标签与外部已打开标签（外网同站子域跳转自动放行）。
- `observe`（`annotate` 默认 true，`viewportOnly` 默认 true，`diff` / `fullPage` / `aria` 可选）：一次返回 Set-of-Marks 编号标注截图 + 视口内可交互元素清单（含现代 React/Vue `cursor: pointer` 控件与 `@(x,y)` 中心坐标）+ 滚动进度与报错摘要；`diff=true` 仅输出同页增量变化。
- `snapshot`（`viewportOnly` / `aria` / `diff` 可选）：精简 DOM 大纲（自动穿透同源嵌套 `iframe` 与开放 Shadow DOM，`diff=true` 做同页增量对比）；`screenshot`（可选 `ref` / `selector` / `fullPage` / `annotate`）。
- `inspect`（可选 `ref` / `selector` / `layout=true`）读取目标元素的焦点、禁用状态、局部命中测试和计算样式。布局审计检查溢出、截断、重叠、断链图、低对比度及运行时错误，无需 `evaluate` 审批。
- `emulate`（`device="desktop"|"tablet"|"mobile"`、`colorScheme="dark"|"light"|"no-preference"`、`reducedMotion="reduce"|"no-preference"`、`offline`，支持 `observeAfter=true`）与 `resize`（width 280–1920 / height 220–1600）：模拟响应式设备、暗色主题、减弱动效或离线断网，或精确设置验证视口。
- `fill_form`（1–40 项 `fields`，每项含 `ref`/`selector`/`targetText`/`role`/`label` 与 `value`，可选 `submit`/`submitRef`/`submitSelector`/`observeAfter`）：一次批量填写多字段表单，自动兼容输入框、复选框、原生 `<select>` 与 React/Vue 自定义 ARIA 下拉框。
- `click`、`dblclick`、`right_click`、`hover`、`fill`（原生表单与富文本均支持清空填写并回读校验，可加 `submit`）、`type`（支持 `clear=true`）、`press`（key）、`paste`（`text`/`html`，三平台事务型原生剪贴板富文本粘贴并自动还原原剪贴板，适合飞书/Notion/在线表格/Canvas）、`select`（`values`，同时兼容原生 `<select>` 与现代组件库自定义 `combobox` / `listbox` 下拉框）、`check` / `uncheck`、`scroll`（支持 `direction`/`amount`、传目标滚入或坐标滚动）、`drag`（DOM 或坐标拖拽）、`dialog`（预设 `alert`/`confirm`/`prompt`）、`batch`（支持 1–12 步 `navigate`/`fill_form`/`wait`/`click`/`assert_text`/`console`/`network`/`observe`/`screenshot`/`snapshot`/`resize`/`emulate` 确定性验证链，或 1–50 步微交互；默认出错短路并附步骤号、部分轨迹与最新视口观测）、`script`（单轮沙箱 JS 编排，可组合 `task`/`page`/`mouse`/`keyboard.paste`/`waitForEvent`/`fetch`/`snapshot` 一轮完成多步流程）、`upload`（兼容 `<input type=file>` 与动态 `filechooser`）、`download`（带危险扩展名/MIME/魔数/大小审查）。均支持 `ref` / `selector` / `targetText` / `role` 及坐标 `(x, y)` 兜底，支持三模态确定性重锚定与动作回执（`popups`/`dialog`/`reanchored`），并支持 `observeAfter=true` 与光标 `label`。
- `fetch`（`url`/`method`/`headers`/`body`/`saveAs`）：复用当前页面 Cookie/CORS 发起请求或将二进制直接保存至工作区。
- `cdp`（`method`/`params`）：受控直连隐身 CDP（默认开启 `Stealth` 零 `Runtime.enable`，拦截未审批的整档清理 Cookie/缓存；子代理禁用）。
- `task_space`（`mode="status"|"adopt"|"release"|"finish"`、`tabId`、`keep`）：查看/接管/归还用户标签，并在收尾时仅关闭智能体创建的中间标签。
- `record`（mode="start"|"stop"|"status"）：录制可回放的浏览器动作帧与时间轴。
- `handoff`（kind, reason）：遇到登录、验证码、MFA 或支付结账时释放控制锁定交用户完成。
- `wait`（`loadState="domcontentloaded"|"load"|"networkidle"` / `responseUrl` / `text` / `selector` / `url` / `state="visible"|"hidden"` / `ms`）：等待页面状态、异步接口响应、内容、路由或遮罩消失。
- `console`、`network`（`failedOnly` / `filter` / `method` / `includeBody` / `clear`）读取当前页的脱敏记录。用 `network(filter="/api/save", method="POST")` 查已有请求，`wait(responseUrl="/api/save", method="POST")` 只等后续响应。`clear=true` 读取后清空该页这类记录，含未匹配项。
- `evaluate`（expression）：在页面内执行 JS（浏览器子代理禁用；主代理默认逐次审批，用户在某站点点过「允许在此站点执行脚本」后不再打断；敏感页禁止）。
- `close`：关闭本会话的浏览器页面。

**外网与安全注意**
- 外网浏览传 `external=true` 与 `purpose`；高影响变更动作（`click`/`fill`/`fill_form`/`type`/`press`/`select`/`drag`/`upload`/`download`/`batch`/`evaluate`）需携带当前 `expected_url`（`observe`/`snapshot`/`screenshot`/`scroll`/`hover`/`wait` 无需 `expected_url`）；提交/发送/发布前 `purpose` 须列出对象与影响。
- 支付 / 结账页上的自动交互会被宿主机直接拦截，请用 `handoff(kind="payment")` 交由用户完成；登录与验证码同样交由用户接管，严禁绕过。
- 要看 Pilot 自己的界面，打开本机工作台地址，不要重启当前桌面进程。
