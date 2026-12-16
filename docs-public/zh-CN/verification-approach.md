# 与验证类工具的差异

[English](../verification-approach.md) | [简体中文](verification-approach.md)

> 最后更新：2026-12-15

市面上已有不少让 AI 完成声明可被核对的工具——例如外部验证脚本（`donecheck`）、CLI / 编辑器钩子（`agent-done-or-not`）、独立评审插件（`Crucible`）或提示词检查清单。它们的共同架构特征是：**挂在 Agent 外部**，在某个时间点检查单次代码改动。

---

## 1. 为什么 Pilot 将验证内建到运行时中

| 对比维度 | 外部验证包装工具 | Pilot（运行时内生验证） |
| --- | --- | --- |
| **证据来源** | 用户自行对接外部脚本，在事后另跑一遍 | 随工具执行、命令退出码与宿主机侧浏览器观测原生落账，与运行记录同源 |
| **覆盖范围** | 通常仅覆盖单次代码 Diff | 统一覆盖代码改动、Office / 报告成果、浏览器观测与多生态命令检查 |
| **产物绑定关系** | 通常绑定一次提交或单次检查调用 | 强绑定工作区/文件内容指纹（`WorkspaceFingerprint`）；后续任何改动自动把旧证据标为 `STALE`（`ValidationReason.STALE_CANDIDATE`） |
| **跨端一致性** | 绑定单一终端或编辑器 | Web、Electron 桌面端与 Android 客户端读取同一本 `ValidationLedger` 与同一 8 位指纹前缀 |
| **证据过期状态** | 较少作为一等状态建模 | 与 `UNVERIFIED`（从未验证）和 `FAILED`（校验失败）明确区分的一等状态 |

**一句话概括**：外部验证工具回答「*以前有没有过证据*」；Pilot 进一步回答**「*这份证据对当前文件现在还算不算数*」**。

---

## 2. 三态验证结论生命周期

```mermaid
stateDiagram-v2
    [*] --> UNVERIFIED
    UNVERIFIED --> VERIFIED : "必跑检查针对当前 WorkspaceFingerprint 全部通过 (exit 0)"
    VERIFIED --> STALE : "任一已追踪文件被改动 (ValidationReason.STALE_CANDIDATE)"
    STALE --> VERIFIED : "针对更新后的指纹重新验证通过"
    UNVERIFIED --> FAILED : "策略检查或验证命令执行失败"
    FAILED --> VERIFIED : "修复问题并重新验证通过"
```

---

## 3. 2026 年 12 月验证纪律升级

结合 Trace 审计与 2026 年 12 月评测结果（[V2 最终报告](../../evaluation/V2_FINAL_FLASH_2026-12-08.md)、[本地 Agent 质量报告](../../evaluation/LOCAL_AGENT_QUALITY_2026-12-12.md)），Pilot 加固了四项验证不变量：

1. **宿主机侧浏览器保存归因**：点击按钮不再等同于保存成功。`browser_agent` 记录宿主机侧观测，核对动作、当前标签页、必需确认文案与源站修订版本——准确拦截 HTTP 500 保存失败与重试回退，而非轻信模型口头汇报。
2. **多生态作用域验证与陈旧报告隔离**：项目测试探测覆盖 Node/TypeScript、Java（Maven/Gradle）、Go、Python 与 Rust 工具链，并针对多模块构建动态伸缩超时（`c92a5cb4`）。混合仓库中的非 Maven 命令不再误读陈旧 Surefire XML（`3b896145`），跳过或仅枚举用例的运行也与真实通过测试严格区分。
3. **缺失 Linter 软放行与零冗余绿灯复检**：当宿主机未安装可选项目 linter 时，`LintGate` 输出脱敏 `> [!NOTE]` 并允许进入已验证的 `COMPLETED` 状态，而非陷入假阴性空转。在 12 月 8 日收尾压力测试中，绿灯后的冗余复检从 **6/9（V1）降至 0/11（V2）**，收尾假阴性为 **0.0%**。
4. **写后即时内联诊断**：`InlineCodeDiagnostics` 在 `edit_file` / `write_file` 修改后立即执行轻量检查（常规编辑 `6–32 ms`），让语法或导入错误在抵达最终收尾门禁前即被暴露。

默认编码运行不再在模型背后执行隐藏的项目测试套件。模型通过普通可见工具选择并运行检查，运行时把真实结果绑定到工作区指纹并记入证据账本。完成权回到模型（与 DSH 一致）；既有或无关的构建失败只会作为证据报告，不会静默把任务改成 `VERIFICATION_FAILED`。

---

## 4. 核心实现位置

| 能力 | 源码位置 |
| --- | --- |
| 证据账本（按会话与候选指纹索引） | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java) |
| 结论判定（当前工作区 vs 最新证据） | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java) |
| 三态结论、证据结构与原因代号 | [`ValidationSnapshot.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationSnapshot.java)、[`ValidationEvidence.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationEvidence.java)、[`ValidationReason.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationReason.java) |
| 工作区与产物指纹 | [`WorkspaceFingerprint.java`](../../pilot-server/src/main/java/com/pilot/server/validation/WorkspaceFingerprint.java) |
| 成果登记绑定验证结论 | [`pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java`](../../pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java) |
| 产物变更过期时自动撤销人工验收 | [`pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java`](../../pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java) |

---

## 5. 边界说明

- 以上对比立足架构分层，而非功能数量堆砌——面向单一 CLI 工具链的轻量脚本在其自身场景下往往更直接。
- Pilot 的验证账本仅覆盖运行时实际观测到的文件、命令与浏览器执行，工作区外或带外手工修改绝不会被静默标为已验证。详见[范围与边界](scope.md)。

---

## 相关文档

- [完成凭证、策略与任务交接](completion-capsule.md) — 导出可核验凭证与配置 `pilot.policy.yaml`
- [基准评测与工程验证](benchmarks.md) — 2026 年 12 月评测与 Multi-SWE-bench 实测数据
- [可靠性：持久化、重启与长稳](reliability.md) — 重启后工具账本的持久性与脏文件拒绝复用
- [范围与边界](scope.md) — 明确的验证不覆盖边界
