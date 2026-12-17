按 unified diff 补丁格式修改、新增、删除或重命名文件（已有 edit_file 时通常无需启用，多文件常规编辑优先并行调用 edit_file）。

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

- 修改或删除前先读取原文。每个修改片段连同上下文必须位于已读区间。文件被外部改写时，局部重读并核对最新原文后再提交。Add 的目标文件不能已存在。
- 每个 hunk 要带 2~3 行上下文，使其在文件里唯一命中；命中多处会报错并列出全部命中行号。可以用 `@@ 函数或类名`（支持子串匹配，如 `@@ handleRequest` 可命中对应函数定义）或标准 `@@ -起始行,行数 +起始行,行数 @@` 帮助定位。
- hunk 之间按文件中的出现顺序排列；一个补丁里同一文件只出现一次。
- 失败时按返回的最接近片段或匹配行号修正；同一文件连续失败 2 次即改用聚焦的 `edit_file`，不要反复重发大补丁。
