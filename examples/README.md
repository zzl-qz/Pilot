# Pilot Examples (`examples/`)

> Runnable reference implementations demonstrating Pilot's out-of-process stdio JSON-RPC 2.0 plugin contract (`ext.plugin_host@1`).

[← Repository Root](../README.md) · [Plugin Contracts](../docs-public/plugin-contracts.md) · [API & SDK Reference](../docs-public/api-and-sdk.md)

---

## Available Plugin Examples

| Example | Runtime | Manifest | Exposed Tools | Permissions |
| --- | --- | --- | --- | --- |
| [`plugins/hello-ts/`](plugins/hello-ts/) | Node.js (`node`) | [`manifest.json`](plugins/hello-ts/manifest.json) | `hello_greet`, `word_count` | `read_only` |
| [`plugins/hello-py/`](plugins/hello-py/) | Python 3 (`python3`) | [`manifest.json`](plugins/hello-py/manifest.json) | `py_stats` | `read_only` |

## Directory Layout

```text
examples/
└── plugins/
    ├── hello-ts/
    │   ├── manifest.json    Declares plugin ID, command, capability requirement & timeout
    │   └── plugin.mjs       Node.js stdio JSON-RPC 2.0 loop (plugin.describe / tool.call / plugin.shutdown)
    └── hello-py/
        ├── manifest.json    Declares plugin ID, command, capability requirement & timeout
        └── plugin.py        Python 3 stdio JSON-RPC 2.0 loop (plugin.describe / tool.call / plugin.shutdown)
```

## How the Plugin Protocol Works

Pilot's `PluginHost` (`pilot-kit/src/main/java/com/pilot/kit/ext/PluginHost.java`) spawns each plugin as an isolated child process using the `command` array in `manifest.json` (`${pluginDir}` expands to the plugin's directory) and communicates over newline-delimited JSON-RPC 2.0 on `stdin`/`stdout`:

1. **`plugin.describe`**: Host queries plugin metadata and tool JSON Schemas (`id`, `version`, `tools[]`).
2. **`tool.call`**: Host invokes `{ "name": "<tool>", "arguments": { ... } }` and reads `{ "text": "..." }` (or a JSON-RPC `error`).
3. **`plugin.shutdown`**: Host requests graceful process exit during hot-unload or server shutdown.

## Trying an Example Locally (Without Starting Pilot)

You can smoke-test either plugin directly over `stdin`/`stdout` on macOS, Linux, or Windows:

**Node.js (`hello-ts`):**

```sh
printf '{"jsonrpc":"2.0","id":1,"method":"plugin.describe"}\n{"jsonrpc":"2.0","id":2,"method":"tool.call","params":{"name":"word_count","arguments":{"text":"hello\npilot"}}}\n{"jsonrpc":"2.0","id":3,"method":"plugin.shutdown"}\n' \
  | node examples/plugins/hello-ts/plugin.mjs
```

**Python 3 (`hello-py`):**

```sh
printf '{"jsonrpc":"2.0","id":1,"method":"plugin.describe"}\n{"jsonrpc":"2.0","id":2,"method":"tool.call","params":{"name":"py_stats","arguments":{"numbers":[10,20,12]}}}\n{"jsonrpc":"2.0","id":3,"method":"plugin.shutdown"}\n' \
  | python3 examples/plugins/hello-py/plugin.py
```

**Windows (PowerShell):**

```powershell
@(
  '{"jsonrpc":"2.0","id":1,"method":"plugin.describe"}'
  '{"jsonrpc":"2.0","id":2,"method":"tool.call","params":{"name":"hello_greet","arguments":{"name":"Pilot"}}}'
  '{"jsonrpc":"2.0","id":3,"method":"plugin.shutdown"}'
) | node examples\plugins\hello-ts\plugin.mjs
```

> **Cross-Platform Interpreter Note**: Pilot's plugin host applies host-available interpreter fallback (`python3` / `python` / `py`) when spawning plugins on Windows.

## Related Documentation

- [Plugin Contracts](../docs-public/plugin-contracts.md) ([简体中文](../docs-public/zh-CN/plugin-contracts.md))
- [Skills & Rules](../docs-public/skills-and-rules.md)
- [pilot-kit Module README](../pilot-kit/README.md)
