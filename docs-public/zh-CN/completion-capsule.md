# 完成凭证、验证策略与任务交接

[English](../completion-capsule.md) | [简体中文](completion-capsule.md)

> 最后更新：2026-12-15

这三项运行时原语将「Agent 声称已完成」转化为可审计、可携带的交付物，在模型自然语言之外留下可独立核验的客观证据。

---

## 1. 完成凭证（Completion Bundle）

任意会话均可导出结构化完成凭证：

- `GET /api/sessions/{id}/completion` — 机器可读 JSON 凭证；
- `GET /api/sessions/{id}/completion/markdown` — 可直接粘贴进 PR 或工单的 Markdown 摘要（亦可在工作台检查器中通过 `CopyButton` 一键复制）；
- `POST /api/sessions/{id}/completion/verify` — 仅核对既有证据是否仍匹配当前工作区文件指纹，不会偷偷重跑 Shell 命令。

完成凭证包含：
- 原始目标、约束条件、验收标准、计划完成计数（如 `4/4`）与中途纠正记录；
- 验证结论（`VERIFIED` / `STALE` / `UNVERIFIED`）及机器可读原因代号；
- 校验证据条目：产物指纹、涉及文件、执行命令、退出码、环境指纹与所属运行 ID；
- 宿主机浏览器证据（`browserEvidence`）：真实访问源站、动作 + 当前标签页 + 必需文案 + 源站修订归因（准确区分按钮点击与 HTTP 500 保存失败）、截图/录像路径、下载清单、被拦截动作与异常统计；
- 改动文件清单与逐文件 Diff（有快照时）、策略必跑项与缺失项、适用时的缺失 linter 软放行 `> [!NOTE]` 说明，以及下一步建议。

**核心不变量**：任一已追踪文件被再次修改后，旧证据会立即转为 **`STALE`**，绝不复用过期验收结论。

**macOS / Linux：**

```sh
curl -s http://127.0.0.1:9999/api/sessions/ses_xxx/completion | jq
curl -s http://127.0.0.1:9999/api/sessions/ses_xxx/completion/markdown
curl -s -X POST http://127.0.0.1:9999/api/sessions/ses_xxx/completion/verify | jq
```

**Windows（PowerShell）：**

```powershell
Invoke-RestMethod http://127.0.0.1:9999/api/sessions/ses_xxx/completion
Invoke-RestMethod http://127.0.0.1:9999/api/sessions/ses_xxx/completion/markdown
Invoke-RestMethod -Method Post http://127.0.0.1:9999/api/sessions/ses_xxx/completion/verify
```

![Pilot 桌面端完成卡片、通过的检查记录、绿色已验证状态条与右侧变更检查器统一 Diff](../images/pilot-result-detail-desktop.png)
*桌面端完成与验证视图：展示绿色完成卡片（`4/4` 计划项、3 个改动文件、3 项通过检查）、绿色「已验证」账本状态条，以及右侧「变更」检查器中的 3 文件清单与 `TokenBucketLimiter.java` 语法高亮统一 Diff。*

---

## 2. 验证策略即代码（`pilot.policy.yaml`）

在工作区根目录创建 `pilot.policy.yaml`（或 `.pilot/policy.yaml`）：

```yaml
version: 1
checks:
  "src/**":
    - "mvn -q test"
  "docs/**":
    - "node scripts/check-doc-links.mjs"
  "*.sql":
    - "sqlfluff lint"
completion:
  require: all      # all（默认）或 any
  allowOverride: false
```

### 策略语义
- 任何匹配 Glob 模式的改动，都必须在本次运行中留下对应命令**退出码 `0`** 的记录；
- `require: all` 要求命中的所有命令均通过；`any` 仅要求至少一条通过；
- `allowOverride: false` *（默认）* 会在缺失检查时阻断完成并标记为 `VERIFICATION_FAILED`；策略文件格式损坏时遵循 **fail-closed**；
- 编码工作流会在交付前核对当前版本并指出未满足项，而不会在验证已通过后陷入冗余复检循环（2026 年 12 月 V2 实测绿灯后冗余复检为 `0/11`）。若宿主机缺少可选 linter，`LintGate` 会记录脱敏的 `> [!NOTE]` 软放行提示，不会误阻断已验证的运行；
- 同一命令以最近一次执行结果为准。跳过测试、仅枚举不执行、历史遗留的陈旧 Surefire XML 报告或仅跑窄子集都不能替代完整测试规则。在 `pilot.policy.yaml` 中声明命令并不会自动触发执行——仅通过 Pilot `run_command` 落账的结果才计入证据。

---

## 3. 任务胶囊（Task Capsule，会话交接）

将进行中或已完成的任务完整移交给另一个会话、另一个模型或协作者：

**macOS / Linux：**

```sh
# 导出胶囊
curl -s http://127.0.0.1:9999/api/sessions/ses_xxx/capsule > capsule.json

# 导入到目标项目（可选覆盖 workspace 路径）
curl -s -X POST "http://127.0.0.1:9999/api/projects/prj_xxx/capsules?workspace=/path/to/repo" \
  -H 'Content-Type: application/json' --data-binary @capsule.json
```

**Windows（PowerShell）：**

```powershell
Invoke-RestMethod http://127.0.0.1:9999/api/sessions/ses_xxx/capsule | ConvertTo-Json -Depth 20 | Set-Content capsule.json
Invoke-RestMethod -Method Post `
  -Uri "http://127.0.0.1:9999/api/projects/prj_xxx/capsules?workspace=C:\work\repo" `
  -ContentType "application/json" -InFile capsule.json
```

导入后会在目标项目下新建一条 `WAITING` 状态的会话，并将任务契约、已有证据、文件 Diff 与下一步建议注入上下文——**绝不会自动应用 Diff**，确保任务交接不会绕过人工审阅与审批。导出胶囊可能包含源码差异，请按源代码同等敏感度妥善保管。

---

## 4. 当前边界

- 工作台 **成果** 检查器已提供「完成凭证」与「导出胶囊」按钮；**导入胶囊** 目前通过 REST API 操作。
- 验证策略为工作区级，暂不支持跨分支继承；胶囊导入也不合并 Git 提交历史。

---

## 相关文档

- [与验证类工具的差异](verification-approach.md) — 运行时内生 `ValidationLedger`、宿主机侧浏览器归因与 `STALE` 机制
- [API、Schema 与 SDK](api-and-sdk.md) — REST 接口与 OpenAPI 契约
- [功能与工作台指南](user-guide.md) — 成果与变更检查器操作流
- [范围与边界](scope.md) — 明确的验证不覆盖范围
