# MCP Trust Model

[English](design-mcp-trust.md) | [简体中文](zh-CN/design-mcp-trust.md)

> Last updated: 2026-12-15

This specification explains how Pilot decides whether launching or invoking a Model Context Protocol (MCP) server requires explicit user approval—implemented across `McpTrustStore`, `McpTrustPolicy`, and the Settings/Approval UI.

---

## 1. What Is Trusted

Pilot trusts **the exact normalized startup configuration** (`command + args + env` for `stdio`, or `transport + URL + headers` for Streamable HTTP/SSE)—**never** a server's display name or self-declared `readOnlyHint`. The MCP specification explicitly warns that server annotations are untrusted hints, not security boundaries.

When evaluating a server, Pilot computes:

```text
configHash = SHA-256(normalized startup configuration)
```

Upon user approval, Pilot records `configHash`, workspace path, and server name in `mcp-trust.json`. Any edit to the command, arguments, environment variables, URL, or headers immediately transitions the trust entry to `STALE`, forcing fresh approval before the next launch.

---

## 2. Tool Definition Pinning (Anti-Rug-Pull)

Once a trusted server starts and reports its tools, Pilot hashes every tool definition (`name + description + inputSchema + annotations`) into a per-tool `toolHash` pinned to that trust record:

- **Read-only tool with unchanged `toolHash`**: Executes without re-prompting.
- **Explicitly "Always allow" tool with unchanged `toolHash`**: Executes without re-prompting.
- **Any description/schema mutation, new tool, rename, or config change**: Immediately reverts to per-call approval.
- `readOnlyHint` is **only** consulted for pinned tools belonging to an active `TRUSTED` record.

### Fail-Closed Persistence Rules
- Missing, malformed, or unrecognized `mcp-trust.json` files **fail closed** (every server is treated as `UNTRUSTED`).
- Deleting a server configuration automatically revokes its trust entry.
- `mcp-trust.json` is included in verified Pilot backups.

---

## 3. Trust Lifecycle & Anti-TOCTOU Approval

```mermaid
stateDiagram-v2
    [*] --> UNTRUSTED
    UNTRUSTED --> TRUSTED_UNPINNED : "Approve startup (configHash matches)"
    TRUSTED_UNPINNED --> TRUSTED : "Observe tools & pin toolHash"
    TRUSTED --> STALE : "Startup config modified"
    TRUSTED --> TRUSTED : "Tool schema drift -> per-call approval"
    STALE --> TRUSTED_UNPINNED : "Re-approve updated configHash"
    TRUSTED --> [*] : "Server removed (trust revoked)"
```

| State | Meaning |
| --- | --- |
| `UNTRUSTED` | No trust record exists; initial server launch requires explicit approval. |
| `TRUSTED_UNPINNED` | Startup `configHash` approved; awaiting initial tool listing to pin each `toolHash`. |
| `TRUSTED` | Both startup `configHash` and observed tool definitions match the pinned record. |
| `STALE` | Startup configuration changed after approval; server will not launch without re-approval. |

**Anti-TOCTOU Protection**: Approving and trusting a server submits the exact `configHash` (and `toolHash` for tool-level approvals) rendered on the approval card. If `.mcp.json` or the server's reported tool schema mutated between display and confirmation, the server rejects persistence.

---

## 4. `READ_ONLY` Mode & Safe JSON Import

- **Behavior under `READ_ONLY`**: Ordinary shell commands are blocked in `READ_ONLY` mode. **Already-trusted** MCP servers may still launch because their startup command was previously approved, while untrusted servers remain blocked. Write tools remain blocked regardless of trust state.
- **Strict JSON Paste Import**: Importing JSON in **Settings → MCP** enforces a strict `stdio` field whitelist (`command`, `args`, `env`, `type`) and atomically rejects local privilege fields (`pilotPermissions`, `url`, `disabled`). Corrupted or `> 1 MiB` user config files refuse blind overwrites.

---

## Related Documentation

- [Security & Privacy](security.md) — Overall permission modes and defense-in-depth boundaries
- [Plugin Contracts](plugin-contracts.md) — Versioned contracts for skills, hooks, and external plugins (separate from MCP trust)
- [User Guide](user-guide.md#mcp-servers) — One-click keyless MCP templates and Settings UI
- [API, Schemas & SDKs](api-and-sdk.md) — Out-of-process stdio plugin protocol (`ext.plugin_host@1`)
