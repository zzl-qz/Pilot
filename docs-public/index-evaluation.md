# 代码索引评测

目标：大型仓库里"找定义、找引用、影响面"要快且准，不能因为评测副本或构建产物把索引撑大。

## 方法

- 合成仓库：CodeIndexScaleTest 生成 300 个 Java 文件（10 个包），测量首次索引、二次刷新、改一个文件、
  删一个文件，并校验符号仍可查。
- 真实仓库：用 CodeIndex 对 E:\Pilot 建索引，统计文件数、首次耗时、二次刷新耗时、符号查询延迟。

## 结果（2026-12-13）

| 场景 | 指标 |
| --- | --- |
| 合成 300 文件 | 首次 0.85s，二次增量 0.22s，查询 0.2ms |
| 真实仓库（修复前） | 5,739 文件，首次 17.6s，二次 5.5s（把 .pilot-eval 评测副本也索引了） |
| 真实仓库（修复后） | 2,839 文件，首次 6.8s，二次 2.2s |

修复：CodeIndexDiskReader 的跳过目录加入 .pilot-eval 与 .pilot-maintenance，评测副本不再进入索引，
同名符号不再重复（如 AgentLoop 从 22 条重复降到 6 条真实定义）。

真实仓库查询延迟：RunStarter 42µs、CodeIndex 55µs、RunCommandTool 36µs、SessionService 43µs；
AgentLoop 首次 6.4ms（冷启动），后续同量级。

## 复现

``bash
mvn -o -pl pilot-core -am -Dtest=CodeIndexAndGraphTest,CodeIndexScaleTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
``

真实仓库评测可写一个临时 IndexEval：
ew CodeIndex(Path.of("E:\\Pilot"))，调用
efreshWorkspace() 两次并打印 countIndexedFiles() / indDefinitions(name)。

## 还差

- 二次刷新仍会对全部文件做哈希（2,839 文件约 2.2s），超大 monorepo 需要持久化索引或 mtime 快路径加强。
- 引用检索是标识符级，跨模块影响面仍靠 CodeGraph，没有类型解析。