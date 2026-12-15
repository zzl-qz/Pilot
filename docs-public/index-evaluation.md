# Code Index Evaluation

[English](index-evaluation.md) | [简体中文](zh-CN/index-evaluation.md)

> Last updated: 2026-12-15

In large repositories, `code_symbol` definition lookups, reference scans, and impact tracing must stay fast and accurate without letting build outputs or evaluation copies bloat the symbol index. This document records Pilot's `CodeIndex` / `CodeGraph` benchmarks and known limitations.

---

## 1. Methodology

- **Synthetic 300-file repository (`CodeIndexScaleTest`)**: Generates 300 Java files across 10 packages and measures initial indexing, incremental refresh, single-file modification, single-file deletion, and post-mutation symbol lookup accuracy.
- **Real repository baseline**: Indexes the full Pilot repository with `CodeIndex`, recording indexed file counts, initial build time, incremental refresh time, and definition query latencies.

---

## 2. Recorded Results (2026-12-13)

| Scenario | Indexed Files | Initial Index | Incremental Refresh | Query Latency |
| --- | ---: | ---: | ---: | ---: |
| **Synthetic 300-file repo** | 300 | `0.85 s` | `0.22 s` | `0.2 ms` |
| **Real Pilot repo (before skip-dir fix)** | 5,739 | `17.6 s` | `5.5 s` | *(bloated by `.pilot-eval` copies)* |
| **Real Pilot repo (after skip-dir fix)** | **2,839** | **`6.8 s`** | **`2.2 s`** | **`36–55 µs`** *(warm)* |

### Root-Cause Fix Applied
`CodeIndexDiskReader` was updated to exclude `.pilot-eval` and `.pilot-maintenance` directories alongside standard build directories. That eliminated duplicate evaluation checkouts from the index—reducing duplicate `AgentLoop` definitions from **22 down to 6 real definitions** and cutting real-repo index time by more than 60%.

### Warm Definition Query Latency (Real Repo, 2,839 Files)

| Symbol | Lookup Latency |
| --- | ---: |
| `RunCommandTool` | `36 µs` |
| `RunStarter` | `42 µs` |
| `SessionService` | `43 µs` |
| `CodeIndex` | `55 µs` |
| `AgentLoop` *(cold first lookup)* | `6.4 ms` *(warm queries match µs range)* |

---

## 3. Reproducing the Evaluation

**macOS / Linux:**

```sh
./mvnw -o -pl pilot-core -am -Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**Windows (PowerShell):**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test
```

To benchmark your own repository programmatically, construct `new CodeIndex(Path.of("/path/to/repo"))`, call `refreshWorkspace()` twice, and inspect `countIndexedFiles()` and `findDefinitions(symbolName)`.

---

## 4. Known Limitations

- **Full-tree hashing on refresh**: Incremental refreshes still hash tracked files (~2.2s for 2,839 files). Very large monorepos will benefit from an on-disk persistent index or an `mtime` fast path in a future milestone.
- **Identifier-level references**: Reference lookup is identifier-based and cross-module impact relies on `CodeGraph` rather than full compiler type resolution. For type-checked diagnostics, Pilot complements `code_symbol` with `code_diagnostics` (`tsc`, `pyright`, `ruff`, `go vet`, `cargo check`, Maven/Gradle) and optional LSP pools.

---

## Related Documentation

- [Engineering Maturity & Improvement Status](improvement-status.md) — Hardening evidence across all subsystems
- [Benchmarks & Verification](benchmarks.md) — Multi-SWE-bench end-to-end coding benchmarks
- [User Guide](user-guide.md#built-in-code-intelligence--git-tools) — Using `code_symbol` and `code_diagnostics`
- [Roadmap & Maturity Matrix](roadmap.md) — Planned persistent index optimizations
