# 范围与边界

[English](../scope.md) | [简体中文](scope.md)

> 最后更新：2026-12-15

这份文档集中回答一个直接问题：**Pilot 主动选择不做什么。** 下列每一条都对应真实代码库中的架构取舍，而非免责声明。

---

## 1. 目标用户

Pilot 面向**独立开发者、学生、个人建造者与独立工程师**——他们需要一套本机优先的 AI 工程工作台，能为每一次文件改动、命令执行与验证检查保留可核对账本，而不是只能盲信一句「已完成！」。

Pilot 主动排除以下两类场景：

| 不面向的场景 | 取舍原因 |
| --- | --- |
| **企业级多用户协作平台** | 企业团队已有集中式 PR 评审、RBAC、SSO 与合规流水线；Pilot 不实现多用户账号、角色权限体系或租户隔离。 |
| **零代码托管 SaaS** | 可验证交付依赖真实本地工作区、本地构建/测试工具链与可审查产物，而非免安装的托管 Web 服务。 |

---

## 2. 明确不承诺事项

| 不承诺项 | 代码库与实现依据 |
| --- | --- |
| **不比底层模型更聪明** | 推理质量由你配置的模型端点决定。Pilot 的价值在于 Harness 工程纪律、有界安全护栏、崩溃恢复，以及把「完成声明」变成可核验事实。 |
| **不是多租户虚拟机沙箱** | macOS Seatbelt 与 Linux bubblewrap 默认隔离文件写入，Windows 使用 fail-closed 受限令牌 + Low 完整性运行器（`partial` 强度）。本机 OS 沙箱**不能**替代虚拟机、容器或独立系统账号。 |
| **Windows 沙箱强度为 `partial` 而非 `full`** | Windows 受限令牌运行器限制文件写入（`WORKSPACE_WRITE` / `READ_ONLY`），但放开文件读取与网络，且 NTFS 硬链接属于已知系统边界；`/api/health` 如实回报 `enforcement: "partial"`。见[Windows 命令沙箱](windows-sandbox.md)。 |
| **Office 生成不等价于 Microsoft Office 排版** | 内置预览与 `office` 工具（`poi-ooxml`、`pdfbox`）面向结构化 DOCX / XLSX / PPTX / PDF 交付，不承诺 VBA 宏或与 Microsoft Office 像素级一致的复杂排版。 |
| **不支持多租户远程协作** | `PILOT_SECURITY_MODE=token` 仅校验单个共享 Bearer 令牌，没有按用户、角色或会话粒度的隔离。见[安全与隐私](security.md#6-远程访问)。 |
| **不在无人审核下执行不可逆外部动作** | 支付/结账页面、人机验证（CAPTCHA）门控与高危命令红线始终硬拦截或移交人工，绝不自主绕过。 |
| **Android 端无后台系统推送** | Android 伴侣应用（`0.2.7-preview`）在前台活跃时同步状态，不实现系统级后台推送通知；当前也不覆盖 iOS。 |

---

## 3. 明确不覆盖范围

- **验证只覆盖运行时记录到的产物**：绕过 Pilot 文件工具进行的改动（Shell 命令内部修改、外部编辑器修改或手工改动）不会被静默宣称为「已验证」；任一已追踪文件发生变更都会立即使既有证据过期（`STALE`）。
- **不盲目重放历史命令**：`ValidationLedger` 保存的是命令摘要、退出码与工作区指纹，调用 `POST /api/sessions/{id}/completion/verify` 只核对现有证据是否仍覆盖当前文件，不会偷偷重跑历史 Shell 命令。
- **单机协调**：工作区目录租约、SQLite 事件存储与定时任务均运行在单台本机上，不包含分布式集群协调层。
- **孤儿子进程与合并中途 `SIGKILL`**：后台命令持有者被强杀后，Pilot 仅将任务标为 `INTERRUPTED` 并保留原 PID，绝不向未归属 PID 发信号（避免 PID 复用误杀）；worktree 合并写回中途遭遇 `SIGKILL` 时，不会自动静默回滚或重试半写状态。详见[可靠性：持久化、重启与长稳](reliability.md)。

---

## 相关文档

- [安全与隐私](security.md) — 权限档位、沙箱、浏览器隐私与远程访问规则
- [Windows 命令沙箱](windows-sandbox.md) — `partial` 隔离边界与 ACL 修复说明
- [与验证类工具的差异](verification-approach.md) — 运行时内生验证的工作原理
- [可靠性：持久化、重启与长稳](reliability.md) — 崩溃边界与自动化持久性证据
- [演进路线图与成熟度矩阵](roadmap.md) — 各子系统当前成熟度与延后里程碑
