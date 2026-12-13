# 完善状态（2026-12-13）

这一轮按"沙箱模式 → 可靠性 → 子代理上限 → 索引评测 → 诊断"的顺序推进，下面是现在能拿出的证据。

## 已完成

| 能力 | 现状 | 证据 |
| --- | --- | --- |
| 沙箱模式 | 全局 / 项目 / 会话三层，只读、工作区可写、完全访问 | OsSandboxTest、PermissionSettingsTest、EffectivePermissionResolverTest、ProjectControllerTest、SessionApiTest、RunCommandToolTest 工具层端到端 |
| fail-closed 与报告 | 运行器缺失/授权失败不执行，/api/health 与工具结果报 partial | OsSandboxTest、DiagnosticsExportControllerTest |
| 沙箱性能 | 共享缓存固定 cache SID，第二次执行 ~37s → ~0.5s | 实测与 windows-sandbox.md |
| 工作目录 | Windows 运行器支持 --workdir，绝对 workdir 不再被覆盖 | RunCommandToolTest.runsInExtraRootWhenWorkdirIsAbsolute |
| 持久化/重启 | 事件序号连续、重启续写、并发会话不串号、工具账本可复用/拒绝复用 | ServerDurabilitySoakTest |
| 中断恢复 | run / task / 子代理 / 等审批 / worktree 登记 | InterruptedRunRecoveryTest、TaskControlRecoveryTest、SubagentRecoveryTest、GitWorktreesRecoveryTest |
| 进程清理 | 超时、手动 stop、manager 关闭、重启标记未归属 PID | CommandTaskManagerTest、RuntimeChaosStressTest |
| 子代理上限 | 深度 3、步数 18、每 run spawn 6、并发 4 | 代码常量与 SubagentDualModeAndDepthTest |
| 索引 | 300 文件缩比 + 真实仓库基线，跳过评测副本 | CodeIndexScaleTest、CodeIndexAndGraphTest、index-evaluation.md |
| 诊断 | 导出包与诊断页都带运行时形态、数据/临时目录、沙箱模式/强度 | DiagnosticsExportControllerTest |

## 有意后置

- 真实 JVM kill 矩阵：CommandTaskManagerTest.restartMarksUnownedPidInterruptedWithoutSignallingIt
  已覆盖"进程没了、元数据还在"的行为；再加真 kill 集成测试收益有限。
- 打包 exe、自动更新、回滚：等产品阶段做。
- 索引持久化 / mtime 快路径再优化：2,839 文件二次刷新约 2.2s，暂时够用。
- macOS Seatbelt / Linux bwrap 的实机运行：本机只有 Windows，纯函数矩阵已覆盖参数生成。

## 复跑

``bash
mvn -o -pl pilot-core -am -Dtest=OsSandboxTest,RunCommandToolTest,CodeIndexScaleTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
mvn -o -pl pilot-server -am -Dtest=ServerDurabilitySoakTest,InterruptedRunRecoveryTest,SubagentRecoveryTest,GitWorktreesRecoveryTest,DiagnosticsExportControllerTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
node tools/soak-local.mjs --base http://127.0.0.1:9999 --seconds 30 --concurrency 4
``