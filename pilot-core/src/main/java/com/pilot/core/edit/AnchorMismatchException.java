// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Copies;

/**
 * 当行指纹与当前文件内容发生漂移时抛出，携带最新锚点冲突窗口以便调用方一步自愈。
 */
public final class AnchorMismatchException extends RuntimeException {
    private final String fileLabel;
    private final LineAnchor expectedAnchor;
    private final String conflictWindow;

    /**
     * 构造包含文件路径、失配锚点与最新上下文窗口的异常。
     *
     * <p>示例：{@code throw new AnchorMismatchException("App.java", anchor, "10:ab|code");}
     */
    public AnchorMismatchException(String fileLabel, LineAnchor expectedAnchor, String conflictWindow) {
        super(buildMessage(fileLabel, expectedAnchor, conflictWindow));
        this.fileLabel = fileLabel == null ? "<unknown>" : fileLabel;
        this.expectedAnchor = expectedAnchor;
        this.conflictWindow = Copies.text(conflictWindow);
    }

    /**
     * 返回发生锚点漂移的文件标识。
     *
     * <p>示例：{@code String file = exception.getFileLabel();}
     */
    public String getFileLabel() {
        return fileLabel;
    }

    /**
     * 返回校验失败的期望行指纹锚点。
     *
     * <p>示例：{@code LineAnchor expected = exception.getExpectedAnchor();}
     */
    public LineAnchor getExpectedAnchor() {
        return expectedAnchor;
    }

    /**
     * 返回目标行附近带最新指纹的上下文片段。
     *
     * <p>示例：{@code String window = exception.getConflictWindow();}
     */
    public String getConflictWindow() {
        return conflictWindow;
    }

    private static String buildMessage(String fileLabel, LineAnchor expectedAnchor, String conflictWindow) {
        String label = fileLabel == null ? "<unknown>" : fileLabel;
        String anchorText = expectedAnchor == null ? "<null>" : expectedAnchor.format();
        String base = "Anchor mismatch in " + label + " at " + anchorText
            + ": expected current line content to match fingerprint.";
        if (Texts.isBlank(conflictWindow)) {
            return base + " File has no lines around target.";
        }
        return base + "\nCurrent window:\n" + conflictWindow;
    }
}
