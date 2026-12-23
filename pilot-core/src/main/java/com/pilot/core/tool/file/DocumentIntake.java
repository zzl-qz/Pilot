package com.pilot.core.tool.file;

import com.pilot.core.message.Attachment;
import com.pilot.core.tool.ToolResult;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * 用户直接传入的 PDF / Office 文档首轮内容抽取入口，避免仅传递路径导致额外往返
 */
public final class DocumentIntake {

    public record Extract(String text, List<Attachment> images) {
    }

    private DocumentIntake() {
    }

    /**
     * 抽取 PDF 或 Office 正文与渲染图片；格式不支持或抽取失败时返回 null
     */
    public static Extract read(Path file) {
        if (file == null) {
            return null;
        }
        try {
            if (MediaFileReader.isPdf(file)) {
                ToolResult result = MediaFileReader.readPdf(file, file.getFileName().toString(), null);
                return new Extract(result.text(), result.images());
            }
            if (MediaFileReader.isOfficeText(file)) {
                ToolResult result = MediaFileReader.readOfficeText(file, file.getFileName().toString());
                if (result.text().startsWith("ERROR:")) {
                    return null;
                }
                return new Extract(result.text(), List.of());
            }
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
        return null;
    }
}
