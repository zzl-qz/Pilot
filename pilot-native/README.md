# pilot-native

> Optional cross-platform Rust native acceleration layer for Pilot: in-process JDK 25 FFM shared library (`pilot_core_native`) + out-of-process helper (`pilot-exec`) for PTY/ConPTY and macOS Seatbelt sandboxing, with automatic pure-Java fallbacks when absent.

[← Repository Root](../README.md) · [Onboarding Map](../ONBOARDING.md) · [pilot-core](../pilot-core/README.md) · [Desktop Packaging](../pilot-desktop/RELEASE_PACKAGING.md)

---

## Responsibility

`pilot-native` offloads latency-sensitive, OS-level, and parser-heavy workloads from JVM/CLI shims into native Rust while keeping pure-Java fallbacks intact so fresh clones and CI hosts without Rust continue working cleanly:

- **In-process via JDK 25 FFM (`pilot_core_native`)**: 3-symbol C ABI (`pilot_native_version`, `pilot_native_call`, `pilot_native_free`) bridged by `com.pilot.core.nativebridge.PilotNativeLibrary`.
- **Out-of-process helper (`pilot-exec`)**: cross-platform PTY/ConPTY (raw & framed resize protocol) plus direct in-process macOS `sandbox_init()` Seatbelt isolation. Linux sandboxing remains delegated to `bwrap`, and Windows sandboxing remains delegated to `pilot-sandbox.exe` (`pilot-core/src/windows/pilot-sandbox.c`).

## Workspace Layout

```text
pilot-native/
├── Cargo.toml
└── crates/
    ├── pilot-ast/          Tree-sitter multi-language AST symbol & identifier extraction (9 languages)
    ├── pilot-search/       Parallel ripgrep/ignore workspace content, file, IDE & glob search
    ├── pilot-watch/        Native OS filesystem watcher (FSEvents / inotify / ReadDirectoryChangesW)
    ├── pilot-sys/          Native TCP listener port inspection & refcounted awake assertions
    ├── pilot-git/          Native Histogram unified diff & `.git/index` v2/v3/v4 fast reader
    ├── pilot-nlp/          `tiktoken` BPE exact token counting & CJK/code BM25 memory ranking
    ├── pilot-shell/        `tree-sitter-bash` command AST safety inspection (fail-closed)
    ├── pilot-media/        SIMD image inspection & downscaling (PNG / JPEG / GIF / WebP)
    ├── pilot-core-native/  `cdylib` FFM dispatcher bundling the 8 library crates
    └── pilot-exec/         Standalone executable for cross-platform PTY/ConPTY & macOS Seatbelt
```

## Build, Test & Packaging

Run from the repository root (requires Rust toolchain `cargo`):

```sh
# Run clippy + workspace tests + release build + pilot-exec probe
cargo clippy --manifest-path pilot-native/Cargo.toml --workspace --all-targets -- -D warnings
node scripts/build-native.mjs --test

# Stage artifacts into .pilot/native/<os>-<arch>/ for desktop release bundling
node scripts/build-native.mjs --out .pilot/native

# Disable native acceleration at runtime or in tests to verify Java fallbacks
PILOT_NATIVE_ENABLED=false sh mvnw -pl pilot-core -Dtest=PilotNativeBridgeTest test
```

When packaging desktop releases via `scripts/package-desktop-release.mjs`, matching target artifacts are automatically copied into `<bundle>/native/<os>-<arch>/` (from `--native-dir`, `.pilot/native/<os>-<arch>/`, or same-host `pilot-native/target/release/`), where `PilotNativeLocator` discovers them automatically without extra environment variables.
