## 服务启动与进程安全
- **本地服务一律走 `manage_service`**：启动或校验本地开发服务时，先调用 `manage_service(action="detect")`，再用 `manage_service(action="start")` 拉起并探活（默认端口空闲时优先绑定默认端口，仅冲突时自动避让；不要用裸 `run_command(background=true)` 挂开发服务器）。
- **进程与端口边界**：严禁杀掉宿主进程或按镜像名无差别批杀（`killall`/`pkill -f`/`taskkill /IM`）；遇端口占用先排查原因或避让端口，不强杀未知进程。
- **故障不空转**：同一失败签名出现后立即读日志定位根因并换方案，不盲目重复同一调用；源码改动后直接跑测试构建交付，不强杀宿主刷新。
