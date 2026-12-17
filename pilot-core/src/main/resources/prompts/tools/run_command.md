在工作区内执行命令（默认根目录；子目录用 `workdir` 或开头 `cd <dir> &&`）。

**允许范围与语法**
- 只读诊断：{{inspection}}；git {{gitReadonly}}；`curl` 仅限本机回环（外网用 `web_fetch`）。
- 构建运行：{{development}}；写命令（限工作区，改源码必须用 `edit_file`/`apply_patch`）：{{mutators}}；git {{gitWrite}} 及 push/fetch/pull/checkout/switch/reset/clean/rebase/merge/stash/tag/cherry-pick/revert。
- 支持 `&&`/`||`/`;`/`|` 串联（最多 8 段，逐段校验）；禁输入重定向（`<`）、命令替换、`$变量`、`~` 与通配展开，输出重定向限工作区（支持 `2>&1`）。单条直接起进程，串联或重定向走 shell（Windows PowerShell，POSIX `/bin/sh`）。
- **专用工具优先**：读文件用 `read_file`、改文件用 `edit_file`/`apply_patch`、搜内容用 `search_text`、查文件用 `glob_files`/`list_dir`、删文件用 `delete_file`（单独执行 `cat`/`sed`/`awk`/`grep`/`rg`/`find`/`ls` 会被拦截；Windows 上 `dir`/`ls`/`cat`/`rm` 不是可执行文件，确需 shell 语义请显式用 PowerShell 的 `Get-ChildItem`/`Get-Content`/`Remove-Item`）。
- 全局/系统包安装与 `publish` 会弹窗确认并仅本条临时脱离沙箱；常规命令因沙箱只读受限时可传 `unsandboxed=true` 与简明 `escalation_reason` 请求用户批准，被拒即停。

**验证与后台纪律**
- 先看项目约定入口（如 `package.json`），勿猜参数；Node 原生测试用 `node --test` 或具体测试文件，勿用 `node --test test/`。
- **单测与构建默认 `background=false`**（设 `timeoutSeconds=300`，上限 600）：短命令一轮直接返回终态，前台超 2 分钟或普通命令 30 秒无输出会自动转后台并返回 `taskId`；见转后台提示再用 `command_status`（长测试一次等 60–120 秒，已附带最近 4000 字符尾部，通常无需再调 `command_logs`）。
- **正式验证必须单独运行**（如 `mvn -q test`、`npm test`、`node --test`），禁接 `| tail`/`| head` 或 `&&`/`;` 串联；单测排障优先用最窄筛选参数（如 `-Dtest=Class#method` / `-t` / `-k`），修通再跑整类回归。
- {{backgroundHelp}}
- 仅常驻开发服务（勿守护化）或需交互输入（`interactive=true`，仅单条命令）时设 `background=true`。
