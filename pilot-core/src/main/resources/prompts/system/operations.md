## 服务与进程安全
- **本地服务一律走 `manage_service`**：先 `manage_service(action="detect")` 探测再 `start` 拉起探活，不用裸 `run_command` 挂开发服务；文档依赖 `docker compose` 但无可用 Docker 时立即改本地源码构建并经 `manage_service` 启动。
- **进程与端口边界**：禁杀宿主进程或按名批杀（`killall`/`pkill -f`/`taskkill /IM`）；端口占用靠参数/环境变量避让，仅排查服务时禁改业务源码；同失败签名先读日志换路，多模块仓优先在目标子包增量验证。
