在工作区内执行命令（子目录用 `workdir`）。
- 允许范围：只读 {{inspection}}；git {{gitReadonly}}；`curl` 仅本机回环；构建 {{development}}；写命令（改源码须用 `edit_file`/`apply_patch`）{{mutators}}；git {{gitWrite}} 等分支/同步操作。
- 语法与工具分工：在 OS 沙箱内支持原生 Shell 语法（管道/串联、通配符、`$` 变量、`$(...)`、循环/多行脚本、heredoc、子 shell、环境变量与工作区重定向，勿用 `python -c` 包装构建/测试以免影响验证识别）。**专用工具优先**：读文件用 `read_file`、改代码用 `edit_file`/`apply_patch`、搜内容用 `search_text`、查文件用 `glob_files`/`list_dir`。沙箱受限时可传 `unsandboxed=true` + `escalation_reason` 请求批准。
- 验证与后台：单测/构建默认 `background=false`（`timeoutSeconds=300`，上限 600；超 2 分钟自动转后台后用 `command_status` 等 60–120 秒）。正式验证单独运行（禁接 `| tail`/`&&`），排障先跑窄范围（如 `-Dtest=Class#method` / `node --test <file>`），修通再跑整模块回归。{{backgroundHelp}} 仅常驻服务或交互输入（`interactive=true`）设 `background=true`。
