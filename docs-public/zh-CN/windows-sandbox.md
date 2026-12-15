# Windows 命令沙箱（fail-closed）

[English](../windows-sandbox.md) | [简体中文](windows-sandbox.md)

> 最后更新：2026-12-15

在 Windows 平台上，Pilot 通过「**受限令牌（Restricted Token） + Low 完整性级别**」运行器（`pilot-sandbox.exe`）限制 `run_command` 进程可写入的目录范围。其设计与 `windows-acl` 隔离模型对齐：**限制写、不限制读、不限制网络**，且严格遵循 **fail-closed** 原则——一旦隔离环境无法建立，命令直接**拒绝执行**，绝不静默降级到无沙箱本机裸跑。

---

## 1. 安全模型

- **受限令牌**：限制 SID 列表 = `登录 SID + Everyone + 工作区能力 SID`，并将令牌完整性级别降至 **Low**。
  - `登录 SID` 与 `Everyone` 用于进程保活：缺少它们时，`node`/`python` 会在启动阶段报 `0xC0000142`，`git` 打开 `NUL` 会报 `Permission denied`。
  - `Everyone` 隐含的宽泛写权限，通过「**Low 完整性令牌** + 仅对显式授权目录打 **Low 强制标签**」重新压紧。
- **目录授权**：仅对各授权根目录写入一次 ACL（当前工作区、`--write` 构建缓存目录及本次运行的私有临时目录），由 Windows 将可继承 ACE 与 Low 完整性标签传播到子树，同时对 `Everyone` 显式拒绝 `FILE_DELETE_CHILD`。
- **私有临时目录隔离**：私有临时目录必须位于工作区根目录**之外**。创建时 Pilot 会先确保当前用户具备完全控制权限（写入 Low 强制标签需要 `WRITE_OWNER`）。
- **越界写入拦截**：沙箱内命令可正常运行，但尝试向授权目录之外写入文件或修改 `.git/config` 时，系统返回 `Access is denied`。

---

## 2. 隔离强度：`partial`（非 `full`）

Pilot 如实将 Windows 后端的隔离强度标注为 **`partial`**，绝不宣称为 `full`：

- NTFS 硬链接可能让已授权文件从工作区路径之外被访问；
- 不限制文件系统读取（仅限制写入）；
- 被其他 AppContainer 工具修改过自定义 ACL 的目录，Low 完整性进程可能无法读取。

`GET /api/health` 会如实返回 `sandbox.enforcement: "partial"`，诊断页同步展示该真实状态，不会将其包装成虚拟机级完全隔离。

---

## 3. fail-closed 行为与健康诊断

当沙箱运行器二进制缺失、受限令牌创建失败、启动冒烟探测失败或目录 ACL 授权失败时：
- 命令**不会执行**，直接返回退出码 **`127`**；
- `stderr` 输出结构化 `pilot-sandbox:` 诊断信息；
- 工具返回明确的沙箱建立失败错误，而非静默改走无沙箱执行；
- `GET /api/health` 返回 `sandbox.enabled`、`sandbox.available`、`sandbox.mode`、`sandbox.enforcement`、`sandbox.detail` 与 `sandbox.repairHint`（并在 **设置 → 诊断** 中实时展示）。

---

## 4. 运行器构建与放置位置

从源码构建原生 Windows 沙箱运行器：

```powershell
.\scripts\build-windows-sandbox.ps1
```

加载路径优先级：
1. 环境变量 `PILOT_WINDOWS_SANDBOX_RUNNER` 显式指定路径；
2. `<dataDir>/bin/pilot-sandbox.exe`（推荐，可通过 `PILOT_DATA_DIR` 迁移）；
3. 仓库兜底路径 `<repo>/.pilot/bin/pilot-sandbox.exe`。

> **重要**：切勿将 `pilot-sandbox.exe` 放在带有 **Low** 完整性标签的目录中。若运行器自身以 Low 完整性启动，将无法修改工作区 ACL（`SetNamedSecurityInfo` 会返回错误码 `5` / `ACCESS_DENIED`）。

---

## 5. ACL 修复与回滚

当工作区或其父目录缺少 `WRITE_DAC` / `WRITE_OWNER` 权限，或历史受保护子树未继承工作区能力 ACE / Low 标签时，可运行修复脚本：

```powershell
.\scripts\repair-windows-sandbox-acl.ps1 -Path "C:\work\my-repo" -AllowRoot "C:\work\my-repo"
```

`--repair-acl` 的安全行为约束：
- 从目标路径逐级向上检查 `WRITE_DAC` / `WRITE_OWNER`，对缺失目录补齐当前用户完全控制权限并回读验证；
- 对目标子树执行有界扫描，为受 SACL 保护而漏继承的目录补齐能力 ACE 与 Low 标签；
- **仅做增补**：绝不更改目录 Owner、绝不删除已有 `DENY` ACE、绝不跟随 Reparse Point / Junction。

默认在 `<repo>/.pilot/acl-repair/` 下生成三份文件：

| 文件 | 内容说明 |
| --- | --- |
| `acl-report.jsonl` | 每个目录的处理结果与汇总 `recap`（含 `nextAction`） |
| `acl-backup.jsonl` | 修复前以 SDDL 格式记录的 DACL 备份 |
| `acl-restore.ps1` | 按逆序调用 `--restore-acl <path> <sddl>` 的回滚脚本 |

修复后重跑此前失败的命令：
- 若 `recap.nextAction=stop`，说明存在显式 `DENY` ACE 或目录归属其他用户，需由管理员手动处理；
- 若扫描触及安全上限（`truncated`），针对仍失败的更深层子目录再次运行该脚本即可。

---

## 6. 三层三档命令沙箱模式（全局 → 项目 → 会话）

Pilot 在全平台提供三档命令沙箱模式，可在 **设置 → 命令沙箱** 选择，并支持按项目与按会话逐级覆盖：

| 模式 | 行为说明 |
| --- | --- |
| `READ_ONLY` | 命令仅可读取；工作区与构建缓存均不可写，仅本次运行的私有临时目录可写。 |
| `WORKSPACE_WRITE` *（默认）* | 当前工作区、关联项目目录、构建缓存与私有临时目录可写，其余路径只读。 |
| `FULL_ACCESS` | 显式关闭 OS 沙箱，命令直接在本机运行（工具输出中会明确标注）。 |

### 覆盖优先级与接口

生效优先级严格为 **`SESSION > PROJECT > GLOBAL`**：

- **全局**：`PUT /api/settings/sandbox` 传入 `{"mode": "READ_ONLY"}`（兼容旧开关 `{"enabled": false}`）；通过 `GET /api/settings`（`sandboxMode`）与 `GET /api/health`（`sandbox.mode`）查询。
- **项目**：项目编辑器提供 `inherit` / `READ_ONLY` / `WORKSPACE_WRITE` / `FULL_ACCESS` 四选一；项目创建、`PATCH /api/projects/{id}` 与 `PUT /api/projects/{id}/security-preset` 均支持 `sandboxMode`（通过 SQLite 迁移 `v5` 与旧字段 `sandboxEnabled` 保持双写同步）。
- **会话**：**设置 → 命令沙箱 → 当前会话** 仅影响该会话后续执行的命令：
  - `GET /api/sessions/{id}/sandbox-mode` 返回 `sandboxMode`、`sandboxEnabled` 与生效来源（`SESSION`、`PROJECT` 或 `GLOBAL`）；
  - `PUT /api/sessions/{id}/sandbox-mode` 传入 `{"mode": "READ_ONLY"}` 覆盖，传入 `{"mode": "inherit"}` 或 `{"mode": null}` 清除会话覆盖。

已在 Windows 实机通过 `RunCommandToolTest.sandboxModeDecidesWhetherTheToolMayWriteTheWorkspace` 完成端到端验证（同一写工作区命令在 `READ_ONLY` 下被拒、在 `WORKSPACE_WRITE` 下成功）。

---

## 7. 性能优化与工作目录修复

- **共享构建缓存固定 SID 复用**：`.m2` 等共享构建缓存使用固定 Cache SID 一次授权，避免随工作区变化反复重铺 ACL；实测二次工具执行耗时从 **约 37s 降至约 0.5s**。
- **显式 `--workdir` 支持**：Windows 运行器支持 `--workdir`，工具传入的绝对工作目录（如项目关联的额外根目录）不再被主工作区根目录覆盖（`RunCommandToolTest.runsInExtraRootWhenWorkdirIsAbsolute`）。
- **隔离冒烟自检**：启动冒烟改用与工作区分离的系统临时目录，消除了临时目录落在工作区内导致冒烟恒失败的问题。

---

## 相关文档

- [安全与隐私](security.md) — 完整权限模型与跨平台沙箱总览
- [范围与边界](scope.md) — `partial` 沙箱明确不承诺边界
- [工程完善状态](improvement-status.md) — 覆盖 Windows 沙箱行为的测试矩阵
- [故障排查与 FAQ](troubleshooting.md) — 排查沙箱启动、退出码 `127` 与 ACL 错误
