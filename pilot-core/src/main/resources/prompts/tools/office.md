创建、修订并读回检查真实 xlsx/pptx/docx/pdf 文件（无需本机 Office）。路径限工作区；创建与修订一律输出到新 `path`，绝不覆盖 `source_path`。所有写入/编辑动作先用 `create_file` 写 JSON 规格到 `spec_path`。

**动作速查**
- `create_xlsx`：`sheets[{name, rows, header, number_format, merges}]`；公式须用 `{"formula":"..."}`（禁用外部/网络公式，计算失败拒交付）。
- `create_pptx`：`slides[{title, bullets, theme}]`（每页 ≤7 条，标题 ≤45 字、要点 ≤90 字，超限拆页；不宣称视觉精排）。
- `create_docx`：`{title, blocks, pdf_path?}`（`blocks` 支持 `heading`/`paragraph`/`bullet`/`table`/`page_break`；PDF 视觉通过不等价于 Word 版式验收）。
- `create_pdf`：`{title, blocks, font_path?}`（中文自动探测系统字体或由 `font_path` 指定工作区字体，缺字会报错）。
- `edit_xlsx` / `edit_docx` / `edit_pptx`：传 `source_path` + `spec_path` 输出到新 `path`（分别支持 `cells`/`append_rows`、`append`、`append_slides`）。
- `inspect`：重解析内容/公式/页数与需求核对；`render_pptx` / `render_pdf`：渲染 PNG 核查缺字、溢出与遮挡（`render_pdf` 超 4 页用 `pages` 分段，勿用 `read_file` 读产物目录）。

交付前可用 `publish_artifact`（若可用）保存产物并区分结构/公式/视觉与未验证项；`read_file` 可直抽文档文本。勿把产物放私有目录；处理工作台批注时以原文件为 `source_path` 局部修订并报告新路径与读回结果。
