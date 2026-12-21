在工作区内执行命令（子目录优先用 `workdir`）。
- 允许范围：只读 {{inspection}}；git {{gitReadonly}}；`curl` 仅本机回环；构建 {{development}}；写命令（改源码须用 `edit_file`/`apply_patch`）{{mutators}}；git {{gitWrite}} 等分支/同步操作。
- 语法与工具分工：OS 沙箱内支持原生 Shell 语法（管道/串联、通配符、`$`/`$(...)`、循环/多行、heredoc、重定向，勿用 `python -c` 包装构建/测试以免影响验证识别）。**专用工具优先**：读文件 `read_file`、改代码 `edit_file`/`apply_patch`、搜内容 `search_text`、查文件 `glob_files`/`list_dir`。沙箱受限可传 `unsandboxed=true` + `escalation_reason` 请求批准。
- 验证与后台：单测/构建默认 `background=false`（`timeoutSeconds=300`，上限 600；超时自动转后台后用 `command_status` 等终态）。正式验证禁止用管道（`| tail`/`| head`）、`||` 或 `;` 包装以免掩盖退出码；优先用 `workdir`，必要时可用 `&&` 串联前置切目录或编译（如 `cd pkg && npm test`），排障先跑窄范围再全模块回归。{{backgroundHelp}} 仅交互输入（`interactive=true`）或确需后台常驻命令设 `background=true`（本地开发服务请用 `manage_service`）。
