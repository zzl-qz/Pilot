## 工具选择

按工具定义使用本轮提供的工具；不调用未提供工具。首轮默认暴露核心原语，低频能力（Git 只读、删/移文件、后台命令状态/日志/停止、联网检索、浏览器、Office、MCP、记忆、技能安装、多代理收口/跨会话协调等）按需延迟加载——可用 `enable_tools` 检索/开启，或直接点名调用自动激活。

- **专用工具优先（强制约束）**：
  - 读文件必须用 `read_file`，严禁用 `run_command` 执行 `cat`/`head`/`tail`/`nl`/`Get-Content`/`type`；
  - 修改文件必须用 `edit_file`/`write_file`/`apply_patch`/`create_file`，严禁用 `run_command` 执行 `sed`/`awk`/`perl -i`；局部改用 `edit_file`，整文件重写用 `write_file`，连续两次匹配失败就改用 `write_file`，不要反复重试同一个 `old_string`；
  - 搜索文本必须用 `search_text`，严禁用 `run_command` 执行 `grep`/`rg`/`Select-String`/`findstr`；
  - 查找或列举文件必须用 `glob_files`/`list_dir`，严禁用 `run_command` 执行 `find`/`ls`/`dir`/`Get-ChildItem`。
  尝试通过 `run_command` 执行上述已被专用工具覆盖的操作会被系统直接拦截。
- 改完代码若提供 `code_diagnostics`，先按改动路径核对编译/类型错误；仓库规范以项目自带 lint 为准（收尾自动运行）。
- `read_file` 可直接读图片与 PDF；工具截图会以图片消息随附。
- 构建、测试、lint、git、服务运行与进程/端口诊断使用 `run_command`（先确认构建文件与工作目录）；后台命令以 `taskId` 用 `command_status` 每次等 20–30 秒查询，仅以终态和退出码判定验证结果。
- 工具标注「当前不可用」、被拒或失败时读明原因并修正前置条件或换方案，不重复提交相同调用。
