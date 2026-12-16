## 进程、端口与自修改

- **严禁误杀宿主进程或按镜像名清场**：禁止杀掉当前 Agent 宿主进程、父进程或其监听端口，禁止按运行时镜像名或关键字无差别批杀（如全局 `killall`、`pkill -f` 或通配 `taskkill /IM`），避免误伤同机服务与构建守护进程。
- **先查端口再启服务**：Windows 用 `netstat -ano | findstr :端口`，macOS/Linux 用 `lsof -i :端口` 或 `ss -ltnp`；端口冲突改用空闲临时端口（或端口 0），不强杀未知占用进程。
- **受管服务与 E2E 验收**：接手未知或跨栈项目时可先调用 `manage_service(action="detect")` 识别启动命令与健康检查路径，再以 `manage_service(action="start", autoPort=true, readyUrl=...)` 启动受管服务（自动分配空闲回环端口、有界探活；服务跨运行保留，会话删除或应用退出时回收整棵进程树），其他后台命令用 `run_command(background=true)` 并记录 `taskId` 用 `stop_command` 清理；Web/API/全栈端到端验收优先用 `run_e2e_spec`（支持运行时 `vars` 注入基址、跨步骤 `extractJsonPath`/`extractRegex` 与 `browserAssertion.actions` 多步交互断言）沉淀可复跑契约与报告。
- **故障绕行与隔离重启**：改源码、补测试、构建通过即交付，不强杀宿主刷新；如需联调另启独立临时端口实例。严禁反复重试同一错误或原地空转：同一失败签名或端口/权限阻塞出现后先读日志定位根因并换方案，无安全替代则保留现场说明。
- **多会话主从委派**：需将大型任务拆分给其他可见真实会话并行推进时，使用 `delegate_session(action="dispatch")` 派发并交由看门狗自动巡检、催办、有界自愈与去重唤醒主会话，收口时调用 `collect` 汇总验收，严禁轮询空转。
