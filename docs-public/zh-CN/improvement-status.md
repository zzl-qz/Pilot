# 工程完善状态

[English](../improvement-status.md) | [简体中文](improvement-status.md)

> 最后更新：2026-12-15

本状态记录跟踪 Pilot 的核心工程加固主线——**命令沙箱模式 → 持久性与崩溃恢复 → 子代理上限 → 代码索引规模 → 诊断与扩展性**——并将每一项已落地能力与其自动化测试或实测证据一一对应。

---

## 1. 已完成且经验证的能力

| 能力领域 | 当前状态 | 验证证据 |
| --- | --- | --- |
| **三层三档命令沙箱** | 全局 → 项目 → 会话三层覆盖（`SESSION > PROJECT > GLOBAL`），支持 `READ_ONLY`、`WORKSPACE_WRITE` 与 `FULL_ACCESS`。 | `OsSandboxTest`、`PermissionSettingsTest`、`EffectivePermissionResolverTest`、`ProjectControllerTest`、`SessionApiTest`、`RunCommandToolTest`（工具层端到端执行） |
| **fail-closed 沙箱与如实报告** | 运行器缺失或 ACL 授权失败时阻断命令执行（退出码 `127`）；Windows 上 `/api/health` 与工具结果如实报告 `partial`。 | `OsSandboxTest`、`DiagnosticsExportControllerTest` |
| **Windows 沙箱性能优化** | 共享构建缓存采用固定 Cache SID，避免随工作区反复重写 `.m2` 等缓存 ACL；重复工具执行从 **约 37s 降至约 0.5s**。 | 实测基线与[Windows 命令沙箱](windows-sandbox.md) |
| **绝对 `--workdir` 保留** | Windows 运行器支持 `--workdir`，确保项目关联的额外工作区目录不被主工作区根目录覆盖。 | `RunCommandToolTest.runsInExtraRootWhenWorkdirIsAbsolute` |
| **持久化与重启连续性** | 跨重启事件序号连续无跳号、并发会话严格隔离、工具执行账本按文件指纹校验复用。 | `ServerDurabilitySoakTest` |
| **中断状态接管恢复** | 覆盖活跃运行、任务契约、子代理、待审批挂起与已消失 Git worktree 登记清理。 | `InterruptedRunRecoveryTest`、`TaskControlRecoveryTest`、`SubagentRecoveryTest`、`GitWorktreesRecoveryTest` |
| **进程清理与强杀安全** | 覆盖超时终止、手动停止、管理器关闭以及真实进程级 `SIGKILL` 命令持有者与合并中途强杀，绝不误杀陈旧 PID。 | `CommandTaskManagerTest`、`CommandTaskManagerHardKillTest`、`GitWorktreesMergeCrashTest`、`RuntimeChaosStressTest` |
| **子代理安全上限** | 运行时硬上限：最大嵌套深度 **3**、单次步数 **18**、每轮最多派生 **6** 个、最大并发子代理 **4** 个。 | 核心运行时常量与 `SubagentDualModeAndDepthTest` |
| **工作区代码索引** | 300 文件合成规模测试 + 过滤 `.pilot-eval` 与 `.pilot-maintenance` 后的 2,839 文件真实仓库基线。 | `CodeIndexScaleTest`、`CodeIndexAndGraphTest`、[代码索引评测](index-evaluation.md) |
| **实时诊断与脱敏导出** | **设置 → 诊断** 与 `GET /api/diagnostics/export` 同步报告运行时形态、`dataDir`、`tempDir`、沙箱模式与强度，并经 `SecretScrubber` 递归脱敏。 | `DiagnosticsExportControllerTest` |
| **Ego Lite 与外部技能发现** | 内置 `ego-browser` 技能 + 单轮 `/ego-browser` 路由（`releaseTurnControl()`）、25 项内置技能、`~/.agents|~/.agent|~/.claude|~/.cursor/skills` 外部兼容发现与 `/<name>` 回落唤起。 | `EgoBrowserBackendTest`、`BrowserModeTest`、`SkillCatalogTest`、`SkillServiceTest`、`pilot-web` 单元测试集 |

---

## 2. 有意后置项

- **更大范围的 OS 级 JVM 强杀矩阵**：目前已有命令持有者（`CommandTaskManagerHardKillTest`）与 worktree 合并中途（`GitWorktreesMergeCrashTest`）的真实进程级 `SIGKILL` 测试，并辅以 `CommandTaskManagerTest` 的元数据恢复验证；在设计崩溃日志回滚机制前，继续堆叠合成强杀组合的边际收益有限。
- **签名原生安装器、自动更新与自动回滚**：排期至正式产品分发阶段（自包含 `jlink` 桌面归档包已可通过 `scripts/package-desktop-release.mjs` 构建）。
- **磁盘持久化符号索引 / `mtime` 快路径**：2,839 文件二次刷新目前约耗时 `2.2s`，在中大型仓库中可接受；待超大 monorepo 场景需要时再推进持久化索引。
- **单机全覆盖多 OS 物理沙箱实测**：macOS Seatbelt 与 Linux bubblewrap 的参数生成已由单元测试矩阵覆盖；物理实机验证按各平台 CI 与对应宿主 runner 分别执行，不以单一平台结果代替三平台验证。

---

## 3. 本机复跑验证

**macOS / Linux：**

```sh
./mvnw -o -pl pilot-core -am -Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

./mvnw -o -pl pilot-server -am \
  -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test

node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

**Windows（PowerShell）：**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

.\mvnw.cmd -o -pl pilot-server -am `
  "-Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test

node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
```

如需运行统一的跨模块开发验证，可使用 `node scripts/dev-verify.mjs --quick`（或 `--all`）。

---

## 相关文档

- [演进路线图与成熟度矩阵](roadmap.md) — 子系统成熟度总览与近期里程碑
- [可靠性：持久化、重启与长稳](reliability.md) — 详细持久性测试覆盖与崩溃边界
- [Windows 命令沙箱](windows-sandbox.md) — Windows 受限令牌沙箱设计与 ACL 修复
- [代码索引评测](index-evaluation.md) — 符号索引规模与查询延迟实测
