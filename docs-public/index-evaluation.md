# Code Index & Localization Evaluation

[English](index-evaluation.md) | [简体中文](zh-CN/index-evaluation.md)

> Last updated: 2026-12-15

In large engineering repositories, finding the right files, definitions, and references quickly—without letting build outputs or evaluation checkouts bloat the index—determines both response latency and first-edit efficiency. This document records Pilot's benchmarks for **`CodeIndex` / `CodeGraph`**, **`PreFlightLocator`**, **`InlineCodeDiagnostics`**, and **LSP 3.17 / `RepoMap`** as of December 2026.

---

## 1. `CodeIndex` / `CodeGraph` Scale & Query Latency (Dec 13)

### Methodology
- **Synthetic 300-file repository (`CodeIndexScaleTest`)**: Generates 300 Java files across 10 packages and measures initial indexing, incremental refresh, single-file modification, single-file deletion, and post-mutation symbol lookup accuracy.
- **Real repository baseline**: Indexes the full Pilot repository with `CodeIndex`, recording indexed file counts, initial build time, incremental refresh time, and definition query latencies.

### Recorded Results (2026-12-13)

| Scenario | Indexed Files | Initial Index | Incremental Refresh | Query Latency |
| --- | ---: | ---: | ---: | ---: |
| **Synthetic 300-file repo** | 300 | `0.85 s` | `0.22 s` | `0.2 ms` |
| **Real Pilot repo (before skip-dir fix)** | 5,739 | `17.6 s` | `5.5 s` | *(bloated by `.pilot-eval` copies)* |
| **Real Pilot repo (after skip-dir fix)** | **2,839** | **`6.8 s`** | **`2.2 s`** | **`36–55 µs`** *(warm)* |

### Root-Cause Fix & Lexical Precision
- `CodeIndexDiskReader` excludes `.pilot-eval` and `.pilot-maintenance` alongside standard build directories, cutting real-repo index time by more than 60% and reducing duplicate `AgentLoop` definitions from **22 down to 6 real definitions**.
- Dec 2026 lexical fixes (`b1e14ac7`) further tightened Java and Python lexical boundary parsing in `CodeIndex`/`CodeGraph` to avoid false-positive identifier matches inside comments and string literals.

### Warm Definition Query Latency (Real Repo, 2,839 Files)

| Symbol | Lookup Latency |
| --- | ---: |
| `RunCommandTool` | `36 µs` |
| `RunStarter` | `42 µs` |
| `SessionService` | `43 µs` |
| `CodeIndex` | `55 µs` |
| `AgentLoop` *(cold first lookup)* | `6.4 ms` *(warm queries match µs range)* |

---

## 2. `PreFlightLocator`, `InlineCodeDiagnostics` & `LSP 3.17` (Dec 8–12)

Beyond symbol tables, Pilot combines three complementary localization and diagnostic layers measured during the December 2026 evaluation runs ([V2 Final Report](../evaluation/V2_FINAL_FLASH_2026-12-08.md), [Local Context Trials](../evaluation/LOCAL_CONTEXT_2026-12-12.md)):

| Component | Measured Dec 2026 Behavior | Scope & Honesty Note |
| --- | --- | --- |
| **`PreFlightLocator`** | Completed pre-flight target lookup in **0–7 ms** (avg **2.8 ms**) with **19/19 (100%)** read hit rate across V2 tasks; Dec 12 added Chinese UI-copy → i18n key localization (`PreFlightLocatorTest`) so user reports referencing localized UI text resolve directly to source files. | Uses local workspace index & heuristics (0 model tokens). |
| **`InlineCodeDiagnostics`** | Recorded **0 errors / 0 timeouts** across **20 file writes** in V2 (`6–32 ms` latency on ordinary edits), giving immediate syntax/type feedback right after edits. | Complements full project checks (`code_diagnostics` / `CompletionGate`). |
| **LSP 3.17 (`LspPool`) & `RepoMap`** | Aligned to **LSP 3.17** with Pull diagnostics and live file-change synchronization (`c44bfc5a`) managed through a single shared `LspPool`; `code_symbol mode=map` exposes repository-level `RepoMap` overviews. | In V2 small 2–4 file fixtures, `RepoMap` was not triggered (`0/11` runs); its benefit targets medium-to-large multi-package repositories. |

---

## 3. Reproducing the Evaluation

**macOS / Linux:**

```sh
./mvnw -o -pl pilot-core -am -Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest,PreFlightLocatorTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**Windows (PowerShell):**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest,PreFlightLocatorTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test
```

To benchmark your own repository programmatically, construct `new CodeIndex(Path.of("/path/to/repo"))`, call `refreshWorkspace()` twice, and inspect `countIndexedFiles()` and `findDefinitions(symbolName)`.

---

## 4. Known Limitations

- **Full-tree hashing on refresh**: Incremental refreshes still hash tracked files (~2.2s for 2,839 files). Very large monorepos will benefit from an on-disk persistent index or an `mtime` fast path in a future milestone.
- **Identifier-level references vs. full type resolution**: `CodeIndex` / `CodeGraph` reference lookup is identifier-based rather than full compiler type resolution. For type-checked diagnostics, Pilot complements `code_symbol` with `code_diagnostics` (`tsc`, `pyright`, `ruff`, `go vet`, `cargo check`, Maven/Gradle) and optional LSP 3.17 servers via `LspPool`.

---

## Related Documentation

- [Benchmarks & Verification](benchmarks.md) — Dec 2026 Flash V0→V2, Local Context & Multi-SWE-bench results
- [Engineering Maturity & Improvement Status](improvement-status.md) — Hardening evidence across all subsystems
- [User Guide](user-guide.md#built-in-code-intelligence-localization--git-tools) — Using `PreFlightLocator`, `code_symbol`, `write_file`, and `code_diagnostics`
- [Roadmap & Maturity Matrix](roadmap.md) — Planned persistent index optimizations
