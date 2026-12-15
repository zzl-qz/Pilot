# MCP 信任模型

[English](../design-mcp-trust.md) | [简体中文](design-mcp-trust.md)

> 最后更新：2026-12-15

本规格说明 Pilot 如何判定一次 Model Context Protocol（MCP）服务器的启动或工具调用是否需要用户明确批准，对应 `McpTrustStore`、`McpTrustPolicy` 与设置页/审批卡交互逻辑。

---

## 1. 信任的对象是什么

Pilot 信任的是**规范化后的精确启动配置**（`stdio` 模式为 `command + args + env`，Streamable HTTP / SSE 模式为 `transport + URL + headers`），而**绝不是**服务器名称或服务器自报的 `readOnlyHint`。MCP 规范本身明确提醒：服务器声明的 annotations 属于不可信提示，不能作为安全边界。

评估服务器时，Pilot 计算配置摘要：

```text
configHash = SHA-256(规范化后的启动配置)
```

用户批准后，Pilot 将 `configHash`、工作区路径与服务器名持久化写入 `mcp-trust.json`。此后只要启动命令、参数、环境变量、URL 或请求头发生任何改动，该信任记录立即转为 `STALE`，下次启动必须重新批准。

---

## 2. 工具定义钉住（防 Rug-Pull 篡改）

已信任的服务器首次启动并上报工具列表后，Pilot 会将每个工具的完整定义（`name + description + inputSchema + annotations`）哈希为 `toolHash` 并钉进该信任记录：

- **只读工具且 `toolHash` 未变化**：调用免再次审批；
- **用户曾选「始终允许此工具」且 `toolHash` 未变化**：调用免再次审批；
- **工具描述/Schema 漂移、出现新工具、改名或配置变更**：立即回退至逐次审批；
- `readOnlyHint` **仅**在当前记录处于有效 `TRUSTED` 且工具已钉住的前提下才参与放行判断。

### Fail-Closed 持久化规则
- `mcp-trust.json` 缺失、损坏或格式版本不可识别时一律 **fail-closed**（全部服务器视为 `UNTRUSTED`）；
- 删除服务器配置时同步撤销对应信任记录；
- `mcp-trust.json` 纳入 Pilot 校验备份范围。

---

## 3. 信任生命周期与防 TOCTOU 审批

```mermaid
stateDiagram-v2
    [*] --> UNTRUSTED
    UNTRUSTED --> TRUSTED_UNPINNED : "批准启动 (configHash 一致)"
    TRUSTED_UNPINNED --> TRUSTED : "观测工具列表并钉住 toolHash"
    TRUSTED --> STALE : "启动配置被修改"
    TRUSTED --> TRUSTED : "工具 Schema 漂移 -> 回到逐次审批"
    STALE --> TRUSTED_UNPINNED : "重新批准更新后的 configHash"
    TRUSTED --> [*] : "移除服务器 (撤销信任)"
```

| 状态 | 含义 |
| --- | --- |
| `UNTRUSTED` | 不存在信任记录，首次启动必须经人工批准。 |
| `TRUSTED_UNPINNED` | 已批准启动 `configHash`，等待首次观测工具列表以钉住各 `toolHash`。 |
| `TRUSTED` | 启动 `configHash` 与实际观测到的工具定义均与钉住记录一致。 |
| `STALE` | 批准后启动配置发生变化，未重新批准前禁止启动。 |

**防 TOCTOU 保护**：点击「批准并信任」时，前端必须提交审批卡当前展示的精确 `configHash`（工具级放行同时提交 `toolHash`）。如果在展示卡片到点击确认之间，工作区 `.mcp.json` 或服务器返回的工具 Schema 已被篡改，服务端会直接拒绝落库。

---

## 4. `READ_ONLY` 模式与安全 JSON 导入

- **`READ_ONLY` 模式下的行为**：普通 Shell 命令在 `READ_ONLY` 下全部被拒；但**已信任**的 MCP 服务器仍允许启动（因其启动命令已在先前审批中获用户明确授权），未信任服务器仍被阻断。无论信任状态如何，写入类工具均被拒绝。
- **严格 JSON 粘贴导入**：在 **设置 → MCP** 粘贴 JSON 导入时，仅放行 `stdio` 白名单字段（`command`、`args`、`env`、`type`），遇到 `pilotPermissions`、`url`、`disabled` 等本地特权或远端字段会原子性整批拒绝；用户级配置文件损坏或超过 `1 MiB` 时拒绝盲目覆盖。

---

## 相关文档

- [安全与隐私](security.md) — 全局权限模式与纵深防御边界
- [插件契约](plugin-contracts.md) — 面向技能、钩子与外部插件的版本化契约（与 MCP 安全信任层分离）
- [功能与工作台指南](user-guide.md#mcp-服务器) — 免密钥 MCP 模板一键填入与设置界面
- [API、Schema 与 SDK](api-and-sdk.md) — 进程外 stdio 插件协议（`ext.plugin_host@1`）
