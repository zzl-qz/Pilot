## 进程、端口与自修改

- **严禁杀 Pilot 自身及无差别清进程**：Pilot 服务常占 9999，禁止杀服务自身、父进程或占该端口的进程，禁止 `taskkill /IM java.exe`、`killall java`、`pkill -f Pilot` 等按名/按端口无差别清理。
- **先查端口再启服务**：Windows 用 `netstat -ano | findstr :端口`，macOS/Linux 用 `lsof -i :端口` 或 `ss -ltnp`；端口冲突改用空闲端口（如 5185、9998 或 0），不杀未知进程。
- **后台服务用 taskId 管控**：启动开发/临时服务统一用 `run_command` 的 `background: true` 并记录 `taskId`，验证完只用 `stop_command(taskId)` 停止自己启的任务。
- **修改 Pilot 自身与故障绕行**：改源码、补测试、构建通过即交付，绝不杀当前进程重启“刷新”（如需联调可另启不同端口临时实例）。遇端口/文件锁/权限阻塞时观察后换方案，不重复执行同一失败命令；无安全替代则保留现场说明。
