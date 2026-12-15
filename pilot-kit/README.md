# pilot-kit

> Minimal, zero-Spring shared foundation module (`com.pilot:pilot-kit`) at the bottom of Pilot's strictly acyclic Maven hierarchy (`pilot-server → pilot-core → pilot-kit`).

[← Repository Root](../README.md) · [Onboarding Map](../ONBOARDING.md) · [Architecture](../docs-public/architecture.md) · [Plugin Contracts](../docs-public/plugin-contracts.md)

---

## Responsibility

`pilot-kit` provides lightweight, framework-free primitives shared across `pilot-core` and `pilot-server`, plus a `test-jar` artifact for shared test utilities (`com.pilot.kit.test`):

- **Model Wire Adapters (`provider/`)**: Streaming SSE parser (`SseReader`), `WireClient`, `WireAdapter`, `WireMiddleware`, `WireFeature`, and protocol adapters (e.g., `GeminiGenerateContentAdapter`).
- **Out-of-Process Plugin Host (`ext/`)**: Manifest parsing (`PluginManifest`), stdio JSON-RPC 2.0 child-process host (`PluginHost`, `PluginProcess`), and tool descriptors (`PluginToolSpec`).
- **Typed Tool Binding (`tool/`)**: Reflection/record argument binder (`ArgsBinder`), `TypedTool`, `ToolMeta`, and structured binding errors (`ArgsBindingException`).
- **JSON-RPC & Canonical Wire Primitives (`wire/`)**: `RpcDispatcher`, `RpcRequest`, `RpcResponse`, `RpcError`, `PageResult`, `ApiStatus`, `Jsons`, and `CanonicalJson`.
- **Single-Source Schema Primitives (`schema/`)**: `@Param`, `SchemaGen`, `TypeMapper`, and `TsEmitter` used to keep Java contracts aligned with generated schemas and SDKs.
- **Defensive Utilities (`util/`)**: Precondition assertions (`Checks`) and defensive immutable copies (`Copies`).

## Package Layout

```text
pilot-kit/src/main/java/com/pilot/kit/
├── PilotBrand.java       Shared brand metadata
├── ext/                  Out-of-process stdio JSON-RPC plugin host
├── provider/             Model wire client, SSE reader & protocol adapters
├── schema/               Schema generation & TypeScript type mapping helpers
├── tool/                 Typed tool metadata & argument binding
├── util/                 Checks (assertions) & Copies (defensive copies)
└── wire/                 JSON-RPC 2.0 dispatcher, canonical JSON & paging envelopes
```

## Key Dependencies & Invariants

- **Runtime dependencies**: `jackson-databind` (`tools.jackson.core`), `slf4j-api`, and compile-only `lombok`. Zero Spring dependencies.
- **Dependency direction**: `pilot-kit` MUST NOT depend on `pilot-core`, `pilot-server`, or Spring Boot.
- **Acyclic packages**: Every package declares `package-info.java`; package cycles are blocked by `PackageDependencyTest`.
- **Test artifact**: Builds a `test-jar` (`kit-test-jar`) consumed by `pilot-core` and `pilot-server` tests.

## Build & Test Commands

Run from the repository root:

```sh
# macOS / Linux
sh mvnw -B -ntp -pl pilot-kit test
sh mvnw -B -ntp -pl pilot-kit spotless:check checkstyle:check

# Windows (PowerShell)
.\mvnw.cmd -B -ntp -pl pilot-kit test
.\mvnw.cmd -B -ntp -pl pilot-kit spotless:check checkstyle:check
```

## Related Documentation

- [Architecture Overview](../docs-public/architecture.md)
- [Plugin Contracts](../docs-public/plugin-contracts.md)
- [API & SDK Reference](../docs-public/api-and-sdk.md)
- [Code Standards](../CODE_STANDARDS.md)
