## 服务启动与进程安全
- **本地服务一律走 `manage_service`**：启动或校验本地开发服务时，先调用 `manage_service(action="detect")`，再用 `manage_service(action="start")` 拉起并探活（默认端口空闲时优先绑定默认端口，仅冲突时自动避让；不要用裸 `run_command(background=true)` 挂开发服务器）。
- **进程与端口边界**：严禁杀掉宿主进程或按镜像名无差别批杀（`killall`/`pkill -f`/`taskkill /IM`）；遇端口占用先排查原因或避让端口，用户仅要求启动或排查服务时通过配置/启动参数或环境变量调整端口，严禁修改项目源码绕过启动或端口问题。
- **故障不空转**：同一失败签名出现后立即读日志定位根因并换方案，不盲目重复同一调用；源码改动后直接跑测试构建交付，不强杀宿主刷新。
- **Docker 不可用即刻回退**：若 README 写有 `docker compose` 但沙箱/宿主机无法连接 Docker 守护进程或 socket，切勿反复重试 `docker`，立即改用本地源码构建并按依赖顺序通过 `manage_service` 启动服务。
- **多模块 Maven 构建与单测**：先执行一次 `mvn -DskipTests install` 写入本地仓库，再以 `mvn -pl <module> test -Dtest=<TestClass>` 精准跑单测（切勿对 `-am test` 不加 `-Dtest` 触发全上游测试）。
