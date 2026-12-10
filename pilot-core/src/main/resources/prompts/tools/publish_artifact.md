保存工作区内已经生成并检查过的交付文件，或直接发布结构化内联 Markdown 产物（如 `implementation_plan` 实施计划、`walkthrough` 走查文档、`task_list` 任务清单），作为当前任务的不可变成果快照供用户预览、评论与下载。
适用于实施计划、变更走查文档、交互网页/图解、调研报告、表格、文档或成品图片；不要把普通工程源码文件或临时文件登记为成果。
- 已有工作区文件：传 `path` + `title`，支持 html/htm/svg/png/jpg/jpeg/webp/md/txt/csv/json/pdf/docx/xlsx/pptx，单文件最多 8 MiB；交互 HTML/SVG 登记后可在 Pilot 原生沙箱画布直接高保真预览。
- 结构化计划/走查文档：可不传 `path`，直接传 `kind="implementation_plan"` 或 `kind="walkthrough"` 与 `content`（Markdown 正文），系统直接归档为结构化产物而不污染用户 Git 工作区。
sources 填报告实际引用的 HTTP/HTTPS 原始来源（最多 30 个），不伪造引用。系统仅根据 web_fetch 成功回执标记有阅读记录；浏览器阅读或历史压缩后的来源可能没有该记录，这不代表内容真假。
保存成功只代表文件已交付，不代表事实、公式或版式自动通过验证。最终答复说明成果标题、关键结论及未验证事项。
