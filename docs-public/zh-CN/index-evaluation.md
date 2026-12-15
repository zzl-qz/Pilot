# 代码索引评测

[English](../index-evaluation.md) | [简体中文](index-evaluation.md)

> 最后更新：2026-12-15

在大型代码仓库中，`code_symbol` 的定义查找、引用检索与影响面追踪必须既快又准，同时不能让构建产物或评测副本撑大并污染符号索引。本文记录 Pilot 的 `CodeIndex` / `CodeGraph` 基准实测数据与已知局限。

---

## 1. 评测方法

- **合成 300 文件仓库（`CodeIndexScaleTest`）**：动态生成分布于 10 个包中的 300 个 Java 文件，测量首次建索、增量刷新、单文件修改、单文件删除以及变更后的符号查找准确性。
- **真实仓库基线**：使用 `CodeIndex` 索引完整 Pilot 仓库，统计索引文件总数、首次建索耗时、二次增量刷新耗时以及定义查询延迟。

---

## 2. 实测结果（2026-12-13）

| 评测场景 | 索引文件数 | 首次建索 | 增量刷新 | 查询延迟 |
| --- | ---: | ---: | ---: | ---: |
| **合成 300 文件仓库** | 300 | `0.85 s` | `0.22 s` | `0.2 ms` |
| **真实 Pilot 仓库（忽略目录修复前）** | 5,739 | `17.6 s` | `5.5 s` | *（受 `.pilot-eval` 副本污染膨胀）* |
| **真实 Pilot 仓库（忽略目录修复后）** | **2,839** | **`6.8 s`** | **`2.2 s`** | **`36–55 µs`** *（热查询）* |

### 根因修复
更新 `CodeIndexDiskReader`，在标准构建目录之外一并跳过 `.pilot-eval` 与 `.pilot-maintenance`。此举清除了评测副本带来的重复符号——例如 `AgentLoop` 重复定义从 **22 条收敛为 6 条真实定义**，同时将真实仓库建索耗时缩短超过 60%。

### 热定义查询延迟（真实仓库，2,839 文件）

| 符号 | 查询耗时 |
| --- | ---: |
| `RunCommandTool` | `36 µs` |
| `RunStarter` | `42 µs` |
| `SessionService` | `43 µs` |
| `CodeIndex` | `55 µs` |
| `AgentLoop` *（冷启动首次查询）* | `6.4 ms` *（后续热查询落回微秒级）* |

---

## 3. 复现评测

**macOS / Linux：**

```sh
./mvnw -o -pl pilot-core -am -Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**Windows（PowerShell）：**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test
```

如需对自有仓库进行程序化基准测试，可构造 `new CodeIndex(Path.of("/path/to/repo"))`，连续调用两次 `refreshWorkspace()`，并查看 `countIndexedFiles()` 与 `findDefinitions(symbolName)`。

---

## 4. 已知局限

- **增量刷新仍计算全树文件哈希**：当前增量刷新仍会对已追踪文件计算哈希（2,839 文件约耗时 `2.2s`）。超大型 monorepo 将在后续里程碑中受益于磁盘持久化索引或 `mtime` 快路径。
- **标识符级引用匹配**：引用检索基于标识符匹配，跨模块影响面依托 `CodeGraph` 而非完整编译器类型解析。需要严格类型检查诊断时，Pilot 通过 `code_diagnostics`（`tsc`、`pyright`、`ruff`、`go vet`、`cargo check`、Maven / Gradle）以及可选 LSP 池互补。

---

## 相关文档

- [工程完善状态](improvement-status.md) — 全子系统加固验证证据
- [基准评测与工程验证](benchmarks.md) — Multi-SWE-bench 端到端编码基准
- [功能与工作台指南](user-guide.md#内置代码智能与-git-工具) — 使用 `code_symbol` 与 `code_diagnostics`
- [演进路线图与成熟度矩阵](roadmap.md) — 持久化索引后续规划
