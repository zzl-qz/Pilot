package com.pilot.server.attachment;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.file.ReadFileTool;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 会话附件只读读取工具：先校验当前会话的附件归属，再锚定授权文件目录并委托 {@link ReadFileTool}
 * 完成文本分页、PDF 页码、Office 抽取与图片读取，拒绝无关会话与工作区内外的其它路径。
 */
@ToolMeta(name = "read_attachment", parallelSafe = true)
public class ReadAttachmentTool extends BoundTool.ParallelReadOnly<ReadAttachmentTool.Args> {

    public record Args(@Param(desc = "附件绝对路径，来自消息里的「已保存到」提示") String path,
        @Param(desc = "起始行号。正数从 1 开始，负数从末尾数，-1 是最后一行。默认 1", required = false) Integer start_line,
        @Param(desc = "最多读取行数，默认 400，最大 2000", required = false) Integer line_count,
        @Param(desc = "仅 PDF：页码或范围，例如 \"3\" 或 \"2-5\"，默认前 10 页，单次最多 30 页", required = false) String pages) {
    }

    private final Function<String, Path> resolve; // 将输入路径解析并校验为当前会话已授权的附件路径

    public ReadAttachmentTool(Path attachmentDir) {
        this(new PathValidator(Checks.isNotNull(attachmentDir, "attachmentDir 不能为空"))::resolve);
    }

    public ReadAttachmentTool(Function<String, Path> resolve) {
        super(Args.class);
        this.resolve = Checks.isNotNull(resolve, "resolve 不能为空");
    }

    @Override
    public String description() {
        return "读取本会话上传或继承的附件（只读）。path 用消息里「已保存到」提示的绝对路径；"
            + "支持文本分页（start_line/line_count）、PDF 页码（pages）、Office 文本抽取与图片。"
            + "只能读当前会话的附件，其它路径会被拒绝。";
    }

    /** 先确认当前会话能读这个附件，再把确定下来的文件交给普通读文件工具。 */
    @Override
    protected ToolResult executeResult(Args args) {
        try {
            Path file = resolve.apply(args == null ? null : args.path());
            return new ReadFileTool(new PathValidator(file.getParent())).executeResult(buildReadArgs(file, args));
        } catch (RuntimeException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
    }

    /** 读取范围听调用方的，文件路径只能用已经核对过的那个。 */
    private static Map<String, Object> buildReadArgs(Path file, Args args) {
        Map<String, Object> resolved = new HashMap<>();
        resolved.put("path", file.toString());
        if (args == null) return resolved;
        if (args.start_line() != null) resolved.put("start_line", args.start_line());
        if (args.line_count() != null) resolved.put("line_count", args.line_count());
        if (args.pages() != null) resolved.put("pages", args.pages());
        return resolved;
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }
}
