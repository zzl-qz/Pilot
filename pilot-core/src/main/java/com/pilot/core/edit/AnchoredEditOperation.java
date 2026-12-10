// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.edit;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 单条基于行指纹锚点的编辑操作。
 */
public record AnchoredEditOperation(EditAction action, LineAnchor startAnchor, LineAnchor endAnchor,
    String replacementText) {
    public AnchoredEditOperation {
        EditAction validatedAction = Checks.isNotNull(action,
            () -> new IllegalArgumentException("EditAction null is invalid: expected non-null EditAction"));
        LineAnchor validatedStart = Checks.isNotNull(startAnchor,
            () -> new IllegalArgumentException("Start anchor null is invalid: expected non-null LineAnchor"));
        LineAnchor resolvedEnd = endAnchor == null ? validatedStart : endAnchor;
        Checks.isTrue(resolvedEnd.lineNumber() >= validatedStart.lineNumber(),
            () -> new IllegalArgumentException("Anchor range [" + validatedStart.format() + ", " + resolvedEnd.format()
                + "] is invalid: expected endAnchor.lineNumber >= startAnchor.lineNumber"));
        Checks.isTrue(validatedAction != EditAction.INSERT_AFTER || resolvedEnd.equals(validatedStart),
            () -> new IllegalArgumentException("INSERT_AFTER range [" + validatedStart.format() + ", "
                + resolvedEnd.format() + "] is invalid: expected endAnchor equal to startAnchor"));
        action = validatedAction;
        startAnchor = validatedStart;
        endAnchor = resolvedEnd;
        replacementText = Copies.text(replacementText);
    }

    /**
     * 构造替换连续闭区间行的编辑操作。
     *
     * <p>示例：{@code AnchoredEditOperation op = AnchoredEditOperation.replaceRange(start, end, "return 1;");}
     */
    public static AnchoredEditOperation replaceRange(LineAnchor startAnchor, LineAnchor endAnchor,
        String replacementText) {
        return new AnchoredEditOperation(EditAction.REPLACE_RANGE, startAnchor, endAnchor, replacementText);
    }

    /**
     * 构造替换单行的编辑操作。
     *
     * <p>示例：{@code AnchoredEditOperation op = AnchoredEditOperation.replaceLine(anchor, "return 2;");}
     */
    public static AnchoredEditOperation replaceLine(LineAnchor anchor, String replacementText) {
        return new AnchoredEditOperation(EditAction.REPLACE_RANGE, anchor, anchor, replacementText);
    }

    /**
     * 构造在指定锚点行之后插入新内容的操作。
     *
     * <p>示例：{@code AnchoredEditOperation op = AnchoredEditOperation.insertAfter(anchor, "int next = 1;");}
     */
    public static AnchoredEditOperation insertAfter(LineAnchor anchor, String insertedText) {
        return new AnchoredEditOperation(EditAction.INSERT_AFTER, anchor, anchor, insertedText);
    }

    /**
     * 构造删除连续闭区间行的编辑操作。
     *
     * <p>示例：{@code AnchoredEditOperation op = AnchoredEditOperation.deleteRange(start, end);}
     */
    public static AnchoredEditOperation deleteRange(LineAnchor startAnchor, LineAnchor endAnchor) {
        return new AnchoredEditOperation(EditAction.DELETE_RANGE, startAnchor, endAnchor, "");
    }
}
