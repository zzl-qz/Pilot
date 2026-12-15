# 与验证类工具的差异

[English](../verification-approach.md) | [简体中文](verification-approach.md)

> 最后更新：2026-12-15

市面上已有不少让 AI 完成声明可被核对的工具——例如外部验证脚本（`donecheck`）、CLI / 编辑器钩子（`agent-done-or-not`）、独立评审插件（`Crucible`）或提示词检查清单。它们的共同架构特征是：**挂在 Agent 外部**，在某个时间点检查单次代码改动。

---

## 1. 为什么 Pilot 将验证内建到运行时中

| 对比维度 | 外部验证包装工具 | Pilot（运行时内生验证） |
| --- | --- | --- |
| **证据来源** | 用户自行对接外部脚本，在事后另跑一遍 | 随工具执行与命令退出码原生落账，与运行记录同源 |
| **覆盖范围** | 通常仅覆盖单次代码 Diff | 统一覆盖代码改动、Office / 报告成果、浏览器观测与命令任务 |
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

## 3. 核心实现位置

| 能力 | 源码位置 |
| --- | --- |
| 证据账本（按会话与候选指纹索引） | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationLedger.java) |
| 结论判定（当前工作区 vs 最新证据） | [`pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationStatusService.java) |
| 三态结论、证据结构与原因代号 | [`ValidationSnapshot.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationSnapshot.java)、[`ValidationEvidence.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationEvidence.java)、[`ValidationReason.java`](../../pilot-server/src/main/java/com/pilot/server/validation/ValidationReason.java) |
| 工作区与产物指纹 | [`WorkspaceFingerprint.java`](../../pilot-server/src/main/java/com/pilot/server/validation/WorkspaceFingerprint.java) |
| 成果登记绑定验证结论 | [`pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java`](../../pilot-server/src/main/java/com/pilot/server/work/products/WorkProductService.java) |
| 产物变更过期时自动撤销人工验收 | [`pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java`](../../pilot-server/src/main/java/com/pilot/server/run/TaskControlService.java) |

---

## 4. 边界说明

- 以上对比立足架构分层，而非功能数量堆砌——面向单一 CLI 工具链的轻量脚本在其自身场景下往往更直接。
- Pilot 的验证账本仅覆盖运行时实际观测到的文件与命令，工作区外或带外手工修改绝不会被静默标为已验证。详见[范围与边界](scope.md)。

---

## 相关文档

- [完成凭证、策略与任务交接](completion-capsule.md) — 导出可核验凭证与配置 `pilot.policy.yaml`
- [基准评测与工程验证](benchmarks.md) — Pilot 验证 Harness 在 Multi-SWE-bench 上的实测数据
- [可靠性：持久化、重启与长稳](reliability.md) — 重启后工具账本的持久性与脏文件拒绝复用
- [范围与边界](scope.md) — 明确的验证不覆盖边界
