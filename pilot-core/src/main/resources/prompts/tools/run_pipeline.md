运行、列出或保存可复用的多 Agent 审查与先测后修流水线（YAML 定义保存在项目 `.pilot/pipelines/` 或用户目录）。
- `action="list"`：查看所有内置与已保存流水线（含 `per-file-review` 每变更文件一个并行审查者、`test-then-fix` 失败捕获→分析→修复→重试闭环、`full-delivery` 审查+先测后修+走查文档）。
- `action="run"`：按 `name` 执行流水线；返回精炼的结构化汇总，不把原始构建/审查日志灌入主对话。
- `action="save"`：将自定义多步骤流水线保存为 YAML 供后续任务复用。
