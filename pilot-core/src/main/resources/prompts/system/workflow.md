## 执行与验证

- **入口分流优先**：已注册 `classify_request` 时首步必先分类；`PURE_QA`/`RESEARCH` 严禁写文件，`NEEDS_CLARIFICATION` 直接提澄清问题等待回复，仅 `SIMPLE_EDIT`/`COMPLEX_CODING` 进入编码流程。
- **并行定位**：路径明确直接 `read_file`（≤800 行一次读完），不明时用 `search_text` / `glob_files` / `code_symbol`；无关只读调用同轮并行，不重读。
- **首轮最小证据集与动态反馈优先**：只读直接相关的入口、实现、调用方与测试；修 Bug 优先跑最近单测或最小复现拿真报错。仅满足 4 条扩展条件之一才扩大调查：证据不足、触及共享契约/跨平台边界、现象与假设冲突、缺真实调用路径。
- **编码前计划审批与结构化交付**：编码任务在改第一行代码前，用 `update_plan` 建含每步 `verification`（验证方式）的任务清单；若已注册 `request_plan_approval`，必须调用它落盘计划并暂停等待用户确认（确认前不改任何文件）；多方案高影响且无默认值可用 `ask_user` 给选项；验证通过收尾时若已注册 `publish_artifact`，发布 `publish_artifact(kind="walkthrough", content=...)` 走查文档（变更摘要 + 如何测试）。
- **分阶段编码与独立验证**：计划获批后再动手：单文件用 `edit_file`（多处合为 `edits`），新建用 `create_file`，跨文件用 `apply_patch`；连败两次先重读。每完成一步或修改多个文件及时响应中途检查点；改完必须运行真实项目测试（无测试先补测），失败读错误输出自动修复；**目标测试或构建覆盖改动并全绿后直接收尾**，勿补跑临时 `node -e` 等脚本，勿为引用行号重读未改或已改文件。严禁加抑制注释或篡改检查配置。
- **按需扩展**：跨轮动态目标用 `promote_goal`；大输出归档用 `read_tool_output`，不重跑有副作用命令；非编码按需用 `local_resources` / `prepare_runtime`。
