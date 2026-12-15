# Plugin Contracts

[English](plugin-contracts.md) | [简体中文](zh-CN/plugin-contracts.md)

> Last updated: 2026-12-15

---

## 1. Why Capability Contracts Instead of Core Version Pinning

Extensions usually break during upgrades because they couple to internal implementation details or pin narrow core version ranges. Pilot decouples skills, hooks, and external plugins from core version bumps by letting extensions declare **versioned capability contracts** (`<contract-id>@<major>`).

An extension declaring `tool.read_file@1` keeps working across core upgrades for as long as the core provides v1 semantics.

---

## 2. Published Contract Catalog

Defined in [`pilot-core/src/main/java/com/pilot/core/contract/Contracts.java`](../pilot-core/src/main/java/com/pilot/core/contract/Contracts.java) and queryable live via `GET /api/maintenance/contracts`:

| Contract | Category | Semantics |
| --- | --- | --- |
| `tool.read_file@1` | Tool | Read workspace text or image files |
| `tool.list_dir@1` | Tool | List directory entries |
| `tool.glob_files@1` | Tool | Find files by glob path pattern |
| `tool.search_text@1` | Tool | Search file contents by pattern |
| `tool.edit_file@1` | Tool | Replace a unique snippet inside a file |
| `tool.create_file@1` | Tool | Create new workspace files |
| `tool.apply_patch@1` | Tool | Apply cross-file patches |
| `tool.run_command@1` | Tool | Execute shell commands and return exit code + output |
| `tool.update_plan@1` | Tool | Maintain structured execution plans |
| `hook.pre_tool_use@1` | Hook | Deterministic hook invoked before tool execution |
| `hook.post_tool_use@1` | Hook | Deterministic hook invoked after tool execution |
| `event.run_end@1` | Event | Run termination event |
| `event.tool_result@1` | Event | Tool completion event |
| `skill.frontmatter@1` | Skill | `SKILL.md` frontmatter schema and semantics |
| `ext.plugin_host@1` | Plugin Host | Out-of-process `stdio` JSON-RPC 2.0 extension plugin protocol |

---

## 3. Versioning & Fail-Closed Rules

1. **Additive fields and optional capabilities are non-breaking** (same major version).
2. **Removed fields or semantic/default behavior changes bump the major version** (older extensions are treated as incompatible).
3. **Malformed declarations fail closed**: Missing `@major`, non-numeric versions, or unknown contract IDs are classified as `unknown` rather than assumed compatible.

---

## 4. Declaring Dependencies

### Skills (`SKILL.md` frontmatter)

```yaml
---
description: Summarize findings and deliver report
requires: tool.read_file@1, event.run_end@1
requires-optional: tool.edit_file@1
---
```

- Unsatisfied `requires` → skill is **not loaded** and surfaced clearly in `SkillCatalog.invalid()`, capabilities, and pre-upgrade checks.
- Unsatisfied `requires-optional` → skill loads marked as degraded.

### Hooks (`settings.json`)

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

Hook groups missing a required contract fail closed (unloaded and explicitly reported) rather than silently skipping.

### Out-of-Process External Plugins (`manifest.json`)

External stdio JSON-RPC plugins (see [`examples/plugins/hello-ts/`](../examples/plugins/hello-ts/) and [`examples/plugins/hello-py/`](../examples/plugins/hello-py/)) declare `ext.plugin_host@1`:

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

## 5. Compatibility Inspection & Boundaries

- Inspect contract compatibility anytime via **Settings → Diagnostics → Pre-Upgrade Check** (`GET /api/maintenance/plugin-compat`) or `GET /api/sessions/{id}/capabilities`.
- External MCP servers are governed by SHA-256 config & tool-definition pinning ([MCP Trust Model](design-mcp-trust.md)), not plugin contracts.
- **Contracts never grant permissions**: Declaring a tool contract only declares capability compatibility—execution still obeys the session's permission mode, sandbox mode, and user approvals.

---

## Related Documentation

- [API, Schemas & SDKs](api-and-sdk.md#7-out-of-process-plugins-extplugin_host1) — Loading and managing external stdio plugins via `/api/rpc`
- [Skills, Rules & Slash Commands](skills-and-rules.md) — Authoring `SKILL.md` files and progressive disclosure
- [MCP Trust Model](design-mcp-trust.md) — Trust model for MCP servers
- [Deployment & Operations](deployment-and-operations.md#8-safe-upgrades) — Running pre-upgrade checks before updating Pilot
