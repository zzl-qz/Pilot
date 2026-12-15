# 插件契约

[English](../plugin-contracts.md) | [简体中文](plugin-contracts.md)

> 最后更新：2026-12-15

---

## 1. 为什么用能力契约而不是绑定核心版本号

扩展在升级后失效，根因通常不是「核心变了」，而是扩展耦合到了内部实现细节或锁死了狭窄的核心版本号范围。Pilot 通过让技能、钩子与外部插件声明**版本化能力契约（`<contract-id>@<major>`）**，把扩展生态与核心版本号解耦。

只要核心仍提供 v1 语义，声明 `tool.read_file@1` 的扩展就能跨核心版本持续运行，不会被主版本升级一刀切打断。

---

## 2. 已发布契约清单

定义位于 [`pilot-core/src/main/java/com/pilot/core/contract/Contracts.java`](../../pilot-core/src/main/java/com/pilot/core/contract/Contracts.java)，运行时可通过 `GET /api/maintenance/contracts` 实时查询：

| 契约标识 | 类别 | 语义承诺 |
| --- | --- | --- |
| `tool.read_file@1` | 工具 | 读取工作区文本或图片文件 |
| `tool.list_dir@1` | 工具 | 列出目录条目 |
| `tool.glob_files@1` | 工具 | 按 Glob 路径模式查找文件 |
| `tool.search_text@1` | 工具 | 按模式检索文件内容 |
| `tool.edit_file@1` | 工具 | 按唯一匹配替换文件片段 |
| `tool.create_file@1` | 工具 | 创建新工作区文件 |
| `tool.apply_patch@1` | 工具 | 应用跨文件补丁 |
| `tool.run_command@1` | 工具 | 执行 Shell 命令并返回退出码与输出 |
| `tool.update_plan@1` | 工具 | 维护结构化执行计划 |
| `hook.pre_tool_use@1` | 钩子 | 工具执行前触发的确定性钩子 |
| `hook.post_tool_use@1` | 钩子 | 工具执行后触发的确定性钩子 |
| `event.run_end@1` | 事件 | 运行结束事件 |
| `event.tool_result@1` | 事件 | 工具完成结果事件 |
| `skill.frontmatter@1` | 技能 | `SKILL.md` frontmatter Schema 与语义 |
| `ext.plugin_host@1` | 插件宿主 | 进程外 `stdio` JSON-RPC 2.0 扩展插件协议 |

---

## 3. 版本演进与 Fail-Closed 规则

1. **新增字段与新增可选能力属于向后兼容变更**，保持同一主版本号不变。
2. **删除字段或改变语义/默认行为必须递增主版本号**，旧扩展按不兼容处理。
3. **格式错误的声明遵循 fail-closed**：缺少 `@major`、非数字版本号或未知契约 ID 一律归类为 `unknown`，绝不默认假定兼容。

---

## 4. 如何声明依赖

### 技能（`SKILL.md` frontmatter）

```yaml
---
description: 汇总调研结论并输出报告
requires: tool.read_file@1, event.run_end@1
requires-optional: tool.edit_file@1
---
```

- `requires` 不满足 → 技能**不加载**，并在 `SkillCatalog.invalid()`、能力页与升级前体检中明确列出缺口；
- `requires-optional` 不满足 → 技能仍加载，但标注为降级状态。

### 钩子（`settings.json`）

```json
{
  "hooks": {
    "PostToolUse": [
      {
        "matcher": "edit_file",
        "requires": "hook.post_tool_use@1",
        "hooks": [{ "type": "command", "command": "mvn -q spotless:apply" }]
      }
    ]
  }
}
```

缺少必需契约的整组钩子遵循 fail-closed（不加载并显式上报），避免失效钩子被静默跳过。

### 进程外外部插件（`manifest.json`）

外部 stdio JSON-RPC 插件（参考 [`examples/plugins/hello-ts/`](../../examples/plugins/hello-ts/) 与 [`examples/plugins/hello-py/`](../../examples/plugins/hello-py/)）声明 `ext.plugin_host@1`：

```json
{
  "id": "hello-ts",
  "version": "1.0.0",
  "command": ["node", "${pluginDir}/plugin.mjs"],
  "requires": ["ext.plugin_host@1"],
  "permissions": ["read_only"],
  "timeoutSeconds": 10
}
```

---

## 5. 兼容性检查与边界

- 随时可通过 **设置 → 诊断 → 升级前体检**（`GET /api/maintenance/plugin-compat`）或 `GET /api/sessions/{id}/capabilities` 检查所有扩展的契约兼容性。
- 外部 MCP 服务器由启动配置与工具定义 SHA-256 钉住机制治理（见[MCP 信任模型](design-mcp-trust.md)），不属于插件契约层。
- **契约绝不授予权限**：声明工具契约仅声明能力兼容性，实际调用仍受会话权限档位、命令沙箱与人工审批约束。

---

## 相关文档

- [API、Schema 与 SDK](api-and-sdk.md#7-进程外插件extplugin_host1) — 通过 `/api/rpc` 加载与管理外部 stdio 插件
- [技能、规则与斜杠命令](skills-and-rules.md) — 编写 `SKILL.md` 与三级渐进式披露
- [MCP 信任模型](design-mcp-trust.md) — MCP 服务器信任模型
- [部署与运维指南](deployment-and-operations.md#8-安全升级步骤) — 升级 Pilot 前执行兼容性体检
