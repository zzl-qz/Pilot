package com.pilot.core.edit;

import com.pilot.core.util.Texts;
import com.pilot.kit.util.Copies;
import lombok.Getter;

/**
 * 行指纹与当前文件内容发生漂移时抛出，携带最新锚点冲突窗口以便调用方一步自愈
 */
@Getter
public class AnchorMismatchException extends RuntimeException {

    private final String fileLabel; // 发生锚点漂移的文件标识
    private final LineAnchor expectedAnchor; // 校验失败的期望行指纹锚点
    private final String conflictWindow; // 目标行附近带最新指纹的上下文片段

    public AnchorMismatchException(String fileLabel, LineAnchor expectedAnchor, String conflictWindow) {
        super(buildMessage(fileLabel, expectedAnchor, conflictWindow));
        this.fileLabel = fileLabel == null ? "<unknown>" : fileLabel;
        this.expectedAnchor = expectedAnchor;
        this.conflictWindow = Copies.text(conflictWindow);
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
