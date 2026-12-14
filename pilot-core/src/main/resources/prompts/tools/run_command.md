在工作区内执行命令（默认根目录；子目录用 `workdir` 或开头 `cd <dir> &&`）。

**允许范围与语法**
- 只读诊断：{{inspection}}；git {{gitReadonly}}；`curl` 仅限本机回环（外网用 `web_fetch`）。
- 构建运行：{{development}}；写命令（限工作区，改源码必须用 `edit_file`/`apply_patch`）：{{mutators}}；git {{gitWrite}} 及 push/fetch/pull/checkout/switch/reset/clean/rebase/merge/stash/tag/cherry-pick/revert。
- 支持 `&&`/`||`/`;`/`|` 串联（最多 8 段，逐段校验）；禁输入重定向（`<`）、命令替换、`$变量`、`~` 与通配展开，输出重定向限工作区（支持 `2>&1`）。单条直接起进程，串联或重定向走 shell（Windows PowerShell，POSIX `/bin/sh`）。
- **专用工具优先（违规直接拦截）**：读文件用 `read_file`（禁 `cat`/`head`/`tail`/`Get-Content`/`type`），改文件用 `edit_file`/`apply_patch`（禁 `sed`/`awk`），搜内容用 `search_text`（禁 `grep`/`rg`/`Select-String`/`findstr`），查文件/列目录用 `glob_files`/`list_dir`（禁 `find`/`ls`/`dir`/`Get-ChildItem`）。
- 全局/系统包安装与 `publish` 会弹窗确认并仅本条临时脱离沙箱；常规命令因沙箱只读受限时可传 `unsandboxed=true` 与简明 `escalation_reason` 请求用户批准，被拒即停。

**验证与后台纪律**
- 先看项目约定入口（如 `package.json`），勿猜参数；Node 原生测试用 `node --test` 或具体测试文件，勿用 `node --test test/`。
- 构建/测试设 `timeoutSeconds=300`（默认 120，上限 600）；前台超 2 分钟或普通命令 30 秒无输出会自动转后台，见提示后用 `command_status` 查询勿重跑。`command_status` 已附带最近 4000 字符输出尾部，通常不需要再调 `command_logs`；长测试一次等 60–120 秒。缺目录/依赖/命令先修环境。
- **正式验证必须单独运行**（如 `mvn -q test`、`npm test`、`node --test`），禁接 `| tail`/`| head` 或 `&&`/`;` 串联（长输出用 `command_logs` 翻页）；单测排障优先用最窄筛选参数（如 `-Dtest=Class#method` / `-t` / `-k`），修通再跑整类回归。
- {{backgroundHelp}}
- 开发服务用 `background=true` 前台启动（勿守护化），用 `command_logs` 与 `curl -sS -i http://localhost:端口/` 验证；需交互输入时同时设 `interactive=true` 与 `background=true`（仅单条命令）并用 `command_input` 写入。
