在工作区内执行命令（子目录用 `workdir`）。
- 允许范围：只读 {{inspection}}；git {{gitReadonly}}；`curl` 仅本机回环；构建 {{development}}；写命令（改源码须用 `edit_file`/`apply_patch`）{{mutators}}；git {{gitWrite}} 等分支/同步操作。
- 语法：支持最多 8 段 `&&`/`||`/`;`/`|`，禁 `<`、命令替换、`$变量`、`~`、通配展开；输出重定向限工作区（支持 `2>&1`）。临时环境变量直接前置 `KEY=VALUE 命令`（如 `JAVA_HOME=/path/to/jdk mvn test`，三平台通用，勿用 `python -c` 包装构建/测试以免影响验证识别）。读写搜文件请用专用工具（单独 `cat`/`sed`/`awk`/`grep`/`rg`/`find`/`ls` 会被拦）。沙箱受限时可传 `unsandboxed=true` + `escalation_reason` 请求批准。
- 验证与后台：单测/构建默认 `background=false`（`timeoutSeconds=300`，上限 600；超 2 分钟自动转后台后用 `command_status` 等 60–120 秒）。正式验证单独运行（禁接 `| tail`/`&&`），排障先跑窄范围（如 `-Dtest=Class#method` / `node --test <file>`），修通再跑整模块回归。{{backgroundHelp}} 仅常驻服务或交互输入（`interactive=true`）设 `background=true`。
