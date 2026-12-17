把工作区内文本文件中的原文精确替换为新内容。单处修改用 old_string / new_string；同文件多处修改用 edits 数组；跨多个文件的协同修改（含 create: true + content 新建文件）优先合并到一次 files 数组中原子提交，任一处失败整体回滚。
每个 old_string 需在原文件中唯一命中，或通过可选 start_line / end_line（1-based）限定窗口消歧，或传 replace_all: true 批量替换；edits 互不重叠且针对原文件匹配，相邻修改可合成一项。
匹配到多处时补充少量上下文或按报错提示传入 start_line，原文保持足够短且唯一，不要连接相距很远的无关代码。
先用 read_file 或 read_symbol 确认涉及的原文行段。文件被外部改写或有未读行时，按提示局部重读，基于最新原文重新定位后再改。
较大的文本文件也可以改，上限 32MB。改完不要立刻重读整个文件。
