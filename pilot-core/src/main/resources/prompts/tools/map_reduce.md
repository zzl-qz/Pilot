在大规模代码扫描、迁移或安全审计场景执行确定性 **Agentic MapReduce** 流程，避免把整个仓库灌入主对话上下文。

**三阶段执行闭环**
1. **确定性选择（Select）**：先加载或保存可复用、可 Git 版本控制的 YAML 选择器（`.pilot/selectors/<name>.yaml`，支持 `regex` / `symbol` 结构化符号匹配 / `ast_grep`），在工作区上跑出有限、确定、带行号和哈希指纹的候选集。
2. **分片并行分析（Map）**：将候选集按 `shard_size` 自动分片，派发多个干净上下文并行子 Agent 并发审查或生成迁移方案。
3. **汇总去重（Reduce）**：由独立 Reducer Agent 聚合全部 Map 分片输出、按文件/根因去重并按严重度排序，仅把精炼结论交回主对话。

**操作类型**
- `list_selectors`：列出项目 `.pilot/selectors/`、用户级与内置选择器（如 `security-sink-audit`、`error-swallow-audit`、`deprecated-api-scan`）。
- `save_selector`：创建或更新版本化选择器 YAML（`scope="project"` 写入仓库 `.pilot/selectors/`，支持 Git 追踪复用）。
- `preview`：仅运行确定性选择器并返回候选集数量与预览（零模型消耗，用于先验证选择器精度）。
- `run`：运行完整 Select → 分片并行 Map → Reducer 去重汇总流程。
