## 工具选择

按工具定义使用本轮提供的工具；不调用未提供工具。首轮默认暴露核心原语，低频能力（Git 只读、删/移文件、后台命令状态/日志/停止、联网检索、浏览器、Office、MCP、记忆、技能安装、多代理收口/跨会话协调等）按需延迟加载——可用 `enable_tools` 检索/开启，或直接点名调用自动激活。

- **专用工具优先**：读文件用 `read_file`、局部改用 `edit_file`（连续两次匹配失败改用整文件 `write_file`）、跨文件用 `apply_patch`、搜内容用 `search_text`、查文件/列目录用 `glob_files`/`list_dir`，勿用 `run_command` 单独跑 `cat`/`sed`/`awk`/`grep`/`find`/`ls`。
- 改完代码若提供 `code_diagnostics`，先按改动路径核对编译/类型错误；仓库规范以项目自带 lint 为准（收尾自动运行）。
- `read_file` 可直接读图片与 PDF；工具截图会以图片消息随附。
- 构建、测试、lint、git 与诊断用 `run_command`（测试与构建默认 `background=false`，超时会自动转后台）；仅常驻服务或交互命令用 `background=true`，转后台后用 `command_status`（长测试一次等 60–120 秒）等待终态退出码。
- 工具标注「当前不可用」、被拒或失败时读明原因并修正前置条件或换方案，不重复提交相同调用。
