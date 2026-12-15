# 代码索引与定位评测

[English](../index-evaluation.md) | [简体中文](index-evaluation.md)

> 最后更新：2026-12-15

在大型代码仓库中，能否快速、准确地定位目标文件、符号定义与引用——且不被构建产物或评测副本撑大并污染索引——直接决定了响应延迟与首次编辑效率。本文记录截至 2026 年 12 月 Pilot 在 **`CodeIndex` / `CodeGraph`**、**`PreFlightLocator`**、**`InlineCodeDiagnostics`** 与 **LSP 3.17 / `RepoMap`** 上的实测数据与已知局限。

---

## 1. `CodeIndex` / `CodeGraph` 规模与查询延迟（12 月 13 日）

### 评测方法
- **合成 300 文件仓库（`CodeIndexScaleTest`）**：动态生成分布于 10 个包中的 300 个 Java 文件，测量首次建索、增量刷新、单文件修改、单文件删除以及变更后的符号查找准确性。
- **真实仓库基线**：使用 `CodeIndex` 索引完整 Pilot 仓库，统计索引文件总数、首次建索耗时、二次增量刷新耗时以及定义查询延迟。

### 实测结果（2026-12-13）

| 评测场景 | 索引文件数 | 首次建索 | 增量刷新 | 查询延迟 |
| --- | ---: | ---: | ---: | ---: |
| **合成 300 文件仓库** | 300 | `0.85 s` | `0.22 s` | `0.2 ms` |
| **真实 Pilot 仓库（忽略目录修复前）** | 5,739 | `17.6 s` | `5.5 s` | *（受 `.pilot-eval` 副本污染膨胀）* |
| **真实 Pilot 仓库（忽略目录修复后）** | **2,839** | **`6.8 s`** | **`2.2 s`** | **`36–55 µs`** *（热查询）* |

### 根因修复与词法精度
- `CodeIndexDiskReader` 在标准构建目录之外一并跳过 `.pilot-eval` 与 `.pilot-maintenance`，将真实仓库建索耗时缩短超过 60%，并使 `AgentLoop` 重复定义从 **22 条收敛为 6 条真实定义**。
- 2026 年 12 月词法边界修复（`b1e14ac7`）进一步收紧了 `CodeIndex`/`CodeGraph` 对 Java 与 Python 的词法解析，避免注释和字符串字面量内的标识符误命中。

### 热定义查询延迟（真实仓库，2,839 文件）

| 符号 | 查询耗时 |
| --- | ---: |
| `RunCommandTool` | `36 µs` |
| `RunStarter` | `42 µs` |
| `SessionService` | `43 µs` |
| `CodeIndex` | `55 µs` |
| `AgentLoop` *（冷启动首次查询）* | `6.4 ms` *（后续热查询落回微秒级）* |

---

## 2. `PreFlightLocator`、`InlineCodeDiagnostics` 与 `LSP 3.17`（12 月 8–12 日）

除符号表外，Pilot 还结合三层互补的定位与即时诊断机制，以下数据来自 2026 年 12 月评测记录（[V2 最终报告](../../evaluation/V2_FINAL_FLASH_2026-12-08.md)、[本地上下文试验](../../evaluation/LOCAL_CONTEXT_2026-12-12.md)）：

| 组件 | 2026 年 12 月实测表现 | 边界与说明 |
| --- | --- | --- |
| **`PreFlightLocator`** | 在 V2 任务中仅耗时 **0–7 ms**（均值 **2.8 ms**）完成前置目标定位，读取命中率达 **19/19（100%）**；12 月 12 日新增中文界面文案 → i18n 键反查（`PreFlightLocatorTest`），用户反馈里的本地化 UI 文本可直接定位至源码文件。 | 完全依托本地索引与启发式规则（0 模型 Token）。 |
| **`InlineCodeDiagnostics`** | 在 V2 的 **20 次文件写入**中实现 **0 错误 / 0 超时**（常规编辑耗时 `6–32 ms`），在改完文件后立即反馈语法与类型问题。 | 作为全项目 `code_diagnostics` 与 `CompletionGate` 的快速前置互补。 |
| **LSP 3.17（`LspPool`）与 `RepoMap`** | 对齐 **LSP 3.17**，支持 Pull 诊断与实时文件变更同步（`c44bfc5a`），由单一共享 `LspPool` 托管；`code_symbol mode=map` 提供仓库级 `RepoMap` 结构鸟瞰。 | 在 V2 的 2–4 文件微缩测试集上 `RepoMap` 未被触发（`0/11` 轮）；其主要收益面向中大型多包仓库。 |

---

## 3. 复现评测

**macOS / Linux：**

```sh
./mvnw -o -pl pilot-core -am -Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest,PreFlightLocatorTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

**Windows（PowerShell）：**

```powershell
.\mvnw.cmd -o -pl pilot-core -am "-Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest,PreFlightLocatorTest" `
  "-Dsurefire.failIfNoSpecifiedTests=false" test
```

如需对自有仓库进行程序化基准测试，可构造 `new CodeIndex(Path.of("/path/to/repo"))`，连续调用两次 `refreshWorkspace()`，并查看 `countIndexedFiles()` 与 `findDefinitions(symbolName)`。

---

## 4. 已知局限

- **增量刷新仍计算全树文件哈希**：当前增量刷新仍会对已追踪文件计算哈希（2,839 文件约耗时 `2.2s`）。超大型 monorepo 将在后续里程碑中受益于磁盘持久化索引或 `mtime` 快路径。
- **标识符级引用匹配 vs. 完整类型解析**：`CodeIndex` / `CodeGraph` 的引用检索基于标识符匹配而非完整编译器类型解析。需要严格类型检查诊断时，Pilot 通过 `code_diagnostics`（`tsc`、`pyright`、`ruff`、`go vet`、`cargo check`、Maven / Gradle）以及 `LspPool` 托管的可选 LSP 3.17 服务互补。

---

## 相关文档

- [基准评测与工程验证](benchmarks.md) — 2026 年 12 月 Flash V0→V2、本地上下文与 Multi-SWE-bench 结果
- [工程成熟度与完善状态](improvement-status.md) — 全子系统加固验证证据
- [功能与工作台指南](user-guide.md#内置代码智能定位与-git-工具) — 使用 `PreFlightLocator`、`code_symbol`、`write_file` 与 `code_diagnostics`
- [演进路线图与成熟度矩阵](roadmap.md) — 持久化索引后续规划
