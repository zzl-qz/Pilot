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

    /**
     * 构造锚点漂移异常，并把当前目标行附近的最新指纹窗口直接拼进异常信息，方便上层一次重试自愈
     */
    public AnchorMismatchException(String fileLabel, LineAnchor expectedAnchor, String conflictWindow) {
        super(buildMessage(fileLabel, expectedAnchor, conflictWindow));
        this.fileLabel = fileLabel == null ? "<unknown>" : fileLabel;
        this.expectedAnchor = expectedAnchor;
        this.conflictWindow = Copies.text(conflictWindow);
    }

    /**
     * 组装报错文本：带上文件名、失配锚点以及最新上下文窗口，让模型或调用方不用再单独读一遍文件
     */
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
