# Windows 命令沙箱（fail-closed）

Pilot 在 Windows 上用「受限令牌 + Low 完整性标签」限制命令能写哪里。设计对齐 DSH 的
`windows-acl` 后端：**写受限、读不限制、网络不限制**，并且隔离建立不起来时命令直接不执行，
绝不静默改到本机裸跑。

## 模型

- 令牌：限制 SID 列表 = `登录 SID + Everyone + 工作区能力 SID`，并降到 Low 完整性。
  - 登录 SID/Everyone 是 keep-alive：缺了它们，node/python 会在启动阶段 `0xC0000142`，
    git 打开 `NUL` 会报 `Permission denied`。
  - Everyone 带来的宽泛写权限由「令牌 Low + 授权目录 Low 标签」压回来。
- 授权：只对**根目录**写一次（工作区、`--write` 的缓存目录、私有临时目录），Windows 把可继承
  的 ACE 和 Low 标签传播到整棵子树；`Everyone` 被 deny 掉 `FILE_DELETE_CHILD`。
- 私有临时目录必须在工作区之外；创建后先补当前用户完全控制（打 Low 标签需要 `WRITE_OWNER`）。
- 拒绝的写法：命令能跑、但写到工作区外/改 `.git/config` 会得到 Access is denied。

## 强度：partial，不是 full

和 DSH 一样，Windows 后端只能承诺 **partial**：

- NTFS 硬链接可以让授权文件从工作区外访问；
- 读盘不受限（沙箱只限制写）；
- 被其它 AppContainer 工具改过 ACL 的目录可能读不了。

`/api/health` 的 `sandbox.enforcement` 会如实返回 `partial`，界面不要显示成完全隔离。

## fail-closed 与诊断

- 运行器缺失、令牌建不出、冒烟起不来、授权失败：命令**不执行**，退出码 127，stderr 带
  `pilot-sandbox:` 诊断行；工具结果会以 `ERROR: 沙箱未能建立，命令没有执行` 开头。
- `/api/health` 的 `sandbox` 字段给出 `enabled / available / enforcement / detail / repairHint`。

## 修复与回滚

```powershell
.\scripts\repair-windows-sandbox-acl.ps1 -Path "E:\Pilot" -AllowRoot "E:\Pilot"
```

脚本调用运行器的 `--repair-acl`：从目标向上逐级检查 `WRITE_DAC/WRITE_OWNER`，缺的补当前用户
完全控制并回读验证，再对目标子树做有界扫描。只加权限、不改 owner、不删 deny、不跟 reparse point。

输出目录（默认 `<仓库>/.pilot/acl-repair`）：

| 文件 | 内容 |
|---|---|
| `acl-report.jsonl` | 每个目录的处理结果 + `recap`（含 `nextAction`） |
| `acl-backup.jsonl` | 修复前的 DACL（SDDL） |
| `acl-restore.ps1` | 按反向顺序回滚的命令（`--restore-acl <path> <sddl>`） |

修复后重跑原来失败的操作；仍然被拒且 `nextAction=stop` 时，说明有 deny ACE 或目录不归当前用户
所有，需要用户手动处理（脚本不会删 deny、不会改 owner）。

修复还会遍历目标子树，把**缺能力 ACE 或 Low 标签**的目录补齐：SACL 受保护的历史目录不会继承
工作区标签，漏掉就会写入被拒。扫描有上限，日志里出现 `truncated` 时，用仍然失败的那个更深路径
再跑一次脚本即可（一次只修一条链，不动其它地方）。

## 运行器放在哪

优先 `<数据目录>/bin/pilot-sandbox.exe`（数据目录可用 `PILOT_DATA_DIR` 指到别的盘），仓库
`.pilot/bin` 只是兜底。**运行器不能放在带 Low 完整性标签的目录里**：那样它自己也会以 Low
运行，连工作区的 ACL 都改不了（`SetNamedSecurityInfo` 返回 5）。

## 命令沙箱模式

设置 → 命令沙箱里有三档，默认「工作区可写」：

| 模式 | 行为 |
|---|---|
| 只读 | 命令只能读；工作区和构建缓存都不可写，private temp 可写 |
| 工作区可写（默认） | 工作区、构建缓存、本次私有临时目录可写，其它位置只读 |
| 完全访问 | 不套沙箱，命令直接在本机执行（显式选择，工具结果会标明） |

接口：PUT /api/settings/sandbox，{"mode":"READ_ONLY"} 或 {"enabled":false}（兼容旧开关）。
GET /api/settings 返回 sandboxMode；/api/health 的 sandbox.mode 同样返回当前模式。

## 项目级沙箱模式

项目可以覆盖全局模式，优先级：会话显式覆盖 > 项目预设 > 全局设置。

- 项目编辑器里的「命令沙箱」四选一：继承全局 / 只读 / 工作区可写 / 完全访问。
- 接口：项目创建、PATCH /api/projects/{id}、PUT /api/projects/{id}/security-preset 都接受
  sandboxMode；旧字段 sandboxEnabled 仍兼容（true → 工作区可写，false → 完全访问）。
- 数据库迁移 v5 增加 projects.sandbox_mode，旧 sandbox_enabled 自动回填；新写入两者保持同步，
  回滚到旧版本仍能读到布尔值。

## 会话级沙箱模式

设置 → 命令沙箱 →「当前会话」可以给单个会话覆盖模式：继承项目/全局、只读、工作区可写、完全访问。

- GET /api/sessions/{id}/sandbox-mode 返回 sandboxMode、sandboxEnabled 和来源
  （SESSION / PROJECT / GLOBAL）。
- PUT /api/sessions/{id}/sandbox-mode，body {"mode":"READ_ONLY"}；{"mode":"inherit"} 或
  {"mode":null} 清除会话覆盖。
- 优先级：会话覆盖 > 项目预设 > 全局默认；只影响该会话后续命令。

工具层端到端：RunCommandToolTest.sandboxModeDecidesWhetherTheToolMayWriteTheWorkspace
在 Windows 上真实跑两条命令——只读模式下写工作区被拒、工作区可写模式下同一命令成功，
证明模式不只是参数，而是真的影响工具执行。

## 性能与工作目录

- 共享构建缓存（.m2 等）用固定的 cache SID 授权，不随工作区变化重复铺 ACL：首次授权可能较慢，
  之后同一台机器上的新工作区只需授权工作区本身。实测第二次工具执行从 ~37s 降到 ~0.5s。
- Windows 运行器支持 --workdir：工具的绝对工作目录不再被工作区根部覆盖。
- 冒烟测试使用系统临时目录，且工作区与私有临时目录分开；修复了"临时目录放在工作区里"导致
  smoke 永远失败的问题。
