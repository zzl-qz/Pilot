package com.pilot.core.tool.file;

import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.PromptedTool;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 创建文件工具公共基类：统一处理参数校验、目标存在性检查、敏感文件审批与预览生成
 */
abstract class CreateFileOperation extends PromptedTool {

    final PathValidator paths; // 工作区路径校验器
    final ReadGuard reads; // 读取状态守卫

    CreateFileOperation(PathValidator paths, ReadGuard reads) {
        super(ToolNames.CREATE_FILE);
        this.paths = Checks.isNotNull(paths, "paths 不能为空");
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
    }

    @Override
    public Map<String, Object> parameters() {
        return ToolSchemas.object(Map.of(
                "path", ToolSchemas.string("工作区内的相对文件路径；文件不能已存在，改已有文件请用 edit_file"),
                "content", ToolSchemas.string("文件的完整内容")),
                List.of("path", "content"));
    }

    /** 校验必填参数、写路径合法性与目标不存在后，交给子类落盘或写入沙箱 */
    @Override
    public final String execute(Map<String, Object> args) {
        // 1. 校验 path 和 content 必填（允许空字符串，不允许缺参）
        String rawPath = ToolSupport.stringArg(args, "path");
        if (rawPath == null) {
            return "ERROR: 缺少参数 path";
        }
        Object contentValue = args == null ? null : args.get("content");
        if (contentValue == null) {
            return "ERROR: 缺少参数 content";
        }
        String content = contentValue.toString();

        // 2. 解析可写路径并拒绝覆盖已存在文件（含沙箱内新建但未落盘的文件）
        Path file;
        try {
            file = paths.resolveWritable(rawPath);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        if (Files.exists(file) || existsInSandbox(file)) {
            return "ERROR: 文件已存在: " + rawPath + "，请改用 edit_file 修改。";
        }
        return create(file, rawPath, content);
    }

    boolean existsInSandbox(Path file) {
        return false;
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return ApprovalDiffPreview.forCreate(args);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        Object path = args == null ? null : args.get("path");
        return path instanceof String value && FileWriteTool.isSensitiveTarget(paths, value);
    }

    abstract String create(Path file, String rawPath, String content);
}
