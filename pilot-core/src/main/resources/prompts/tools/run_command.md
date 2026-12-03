在工作区内执行命令：查看仓库、构建、测试、启动开发服务、探测本机服务。默认工作区根目录；子项目用 `workdir` 指定，例如 `workdir="pilot-web"` 配合 `command="npm test"`，也可以写成 `cd pilot-web && npm test`（开头的 cd 会折算成 workdir，且必须在工作区内）。

**能写什么**
- 查看类（只读，任何权限档位都直接执行）：{{inspection}}；git 只读子命令 {{gitReadonly}}；`curl` 只读请求本机服务。
- 构建与运行（按权限档位审批）：{{development}}。
- 写文件的基础命令（按权限档位审批，路径限工作区内）：{{mutators}}；git 另允许 {{gitWrite}}，以及 push、fetch、pull、checkout、switch、reset、clean、rebase、merge、stash、tag、cherry-pick、revert。完全放行时这些直接执行；逐次批准和自动改文件会先问。改源码请用 edit_file / apply_patch，不要用这些命令改代码。
- 可以用 `&&`、`||`、`;`、`|` 串联最多 8 条，例如 `git diff --stat | head -20`；每一段都单独校验。
- 不是 shell：没有重定向（只放行 `2>&1`）、命令替换、`$变量`、`~`、通配符展开（`*` 原样传给程序），后台运行用 `background=true`。需要通配时让 rg / find / glob_files 自己处理。
- 单条命令直接启动进程、不经过 shell；只有串联或重定向才会交给 shell（Windows 用 PowerShell，macOS/Linux 用 `/bin/sh`）。结果末尾的 `Shell:` 一行就是这次实际用的执行方式。
- 列目录、读文件、搜内容一律优先用 list_dir / read_file / search_text / glob_files，它们在三个系统上表现一致，也不依赖系统里装了什么。
- 确实要用系统命令时按平台写：Windows 用 `Get-ChildItem` / `Get-Content` / `Select-String`，不要写 `dir` / `cat` / `ls` / `find`（Windows 上没有这些可执行文件，单条调用必然启动失败）；macOS 与 Linux 上 `ls` / `cat` / `grep` 可用，但 `rg` 不一定装了，缺了就用 search_text。
- 文件类命令（cat、ls、cp 等）的路径必须在工作区内；`find` 不能带 -exec / -delete；`curl` 只能访问 localhost / 127.0.0.1 / [::1]，外部网页用 web_fetch。
- 全局安装或系统包管理（如 `npm install -g`、`pnpm add -g`、`yarn global`、`bun -g`、`brew install`、`winget/choco/scoop/apt/pipx/cargo install/go install`）与发布包（`publish`）不会直接静默执行，界面会自动弹出高风险确认请用户批准；其中全局/系统安装批准后仅本条命令临时脱离 OS 沙箱在宿主机执行，后续命令自动恢复沙箱。
- 若某条常规命令在 OS 沙箱内因系统目录/全局路径只读或权限受限失败，且确属用户需要的安装或本机配置操作，可重试 `run_command` 并传入 `unsandboxed=true` 与简明的 `escalation_reason`，由用户点击同意后仅本次脱离沙箱执行；若用户拒绝，必须尊重决定并停止重试，绝不可用于提权或破坏性操作。

**怎么用**
- 先读取项目约定的测试入口（如 package.json 的 scripts），不要猜测目录参数或测试框架。Node 原生测试可在项目根目录用 `node --test` 自动发现，或传已确认的具体测试文件；不要把 `node --test test/` 当成通用目录扫描命令，部分 Node 版本会把目录当成模块加载而失败。
- 构建和测试类命令把 timeoutSeconds 设到 300（默认 120，最大 600），不要因为超时就跳过验证。前台最多占两分钟：测试和构建如果还在跑，会转到后台并留下任务 ID，到 timeoutSeconds 才停。普通命令超过 30 秒没有新输出，也会转到后台且不杀掉。看到「已转到后台」就用 command_status 看结果，不要再启动一条同样的命令。几秒内失败是调用方式不对，先改命令。
- 用于验证改动的构建、测试或静态检查必须单独运行，例如 `mvn -q test`、`npm test`、`node --test`；不要接 `| tail` / `| head` 或用 `&&`、`||`、`;` 串联。管道退出码可能只是最后一个命令的结果，串联命令也不会计为正式校验证据。输出会自动截取，长日志用 command_logs 分页读取，无需用管道压缩测试输出。
- 若失败原因是目录、依赖或命令不存在，先修正运行环境再重试；这类错误不代表代码测试失败。
- {{backgroundHelp}}
- 开发服务器应直接运行前台命令并用 background=true 托管，不要再传守护化、脱离进程等参数，以便持续读取日志和停止进程。启动后先用 command_logs 看日志，再用 `curl -sS -i http://localhost:端口/` 确认已就绪（看状态码），若提供 browser 工具，页面行为用它验证。
- 会一直等输入的程序（npm init、REPL、ssh 首连确认）加 `interactive=true` 并同时 `background=true`（只允许单条命令），再用 command_input 逐次写输入；不打算写输入就别加，stdin 会被立刻关闭，这类程序直接拿到 EOF 退出而不是挂到超时。
