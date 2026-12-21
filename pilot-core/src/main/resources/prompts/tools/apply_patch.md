按补丁格式一次提交一个或多个文件的修改、新增、删除或重命名（同时兼容 Codex V4A 与标准 Unified/Git Diff，整份补丁原子校验落盘）。

格式（patch 参数的完整内容）：

```
*** Begin Patch
*** Update File: src/app.ext
@@ function handleRequest
 保持不变的上下文行（行首一个空格）
-要删除的行
+要新增的行
*** Add File: src/helper.ext
+新文件的每一行都以 + 开头
*** Delete File: old/legacy.ext
*** Update File: a/old.ext
*** Move to: a/new.ext
@@
-旧
+新
*** End Patch
```

- 建议修改前先读取目标窗口确认原文，文件被外部改写时须重读后再提交；删除源码文件前须先读取；Add 的目标文件不能已存在。
- 每个 hunk 附带 2~3 行上下文确保唯一命中；重复代码段可用 `@@ 函数或类名`（支持子串匹配，如 `@@ handleRequest`）或 `@@ -起始行,行数 +起始行,行数 @@` 消歧。
- 支持单次补丁内跨文件修改、同文件多处 hunk（可按原文件行号自动重排，且自动合并同文件多个 Update 段落）。
- 匹配失败时先按返回的最接近片段或行号窗口修正；同一文件连续失败 2 次时，先用 `read_file` 重读目标行段，再拆分为更小的单文件 hunk 重试，勿反复猜原文重发大补丁。
