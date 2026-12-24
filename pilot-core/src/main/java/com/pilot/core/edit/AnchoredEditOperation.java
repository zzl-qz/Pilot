package com.pilot.core.edit;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

/**
 * 单条基于行指纹锚点的编辑操作
 */
@Getter
@EqualsAndHashCode
public class AnchoredEditOperation {

    private final EditAction action; // 原子编辑动作
    private final LineAnchor startAnchor; // 起始行指纹锚点
    private final LineAnchor endAnchor; // 结束行指纹锚点
    private final String replacementText; // 替换或插入文本内容

    /**
     * 构造并校验单条锚点编辑操作：结束锚点缺省时退化为单行操作，插入动作必须起止同一行
     */
    public AnchoredEditOperation(EditAction action, LineAnchor startAnchor, LineAnchor endAnchor,
            String replacementText) {
        // 先卡死动作、起始锚点和区间顺序，避免倒挂区间或跨行插入把后面补丁应用搞乱
        EditAction validatedAction = Checks.isNotNull(action, "action 不能为空");
        LineAnchor validatedStart = Checks.isNotNull(startAnchor, "startAnchor 不能为空");
        LineAnchor resolvedEnd = endAnchor == null ? validatedStart : endAnchor;
        Checks.isTrue(resolvedEnd.lineNumber() >= validatedStart.lineNumber(),
                "锚点区间非法，结束行不能小于起始行：[" + validatedStart.format() + ", " + resolvedEnd.format() + "]");
        Checks.isTrue(validatedAction != EditAction.INSERT_AFTER || resolvedEnd.equals(validatedStart),
                "INSERT_AFTER 的起止锚点必须一致：[" + validatedStart.format() + ", " + resolvedEnd.format() + "]");

        this.action = validatedAction;
        this.startAnchor = validatedStart;
        this.endAnchor = resolvedEnd;
        this.replacementText = Copies.text(replacementText);
    }

    /**
     * 构造替换连续闭区间行的编辑操作
     */
    public static AnchoredEditOperation replaceRange(LineAnchor startAnchor, LineAnchor endAnchor,
            String replacementText) {
        return new AnchoredEditOperation(EditAction.REPLACE_RANGE, startAnchor, endAnchor, replacementText);
    }

    /**
     * 构造替换单行的编辑操作
     */
    public static AnchoredEditOperation replaceLine(LineAnchor anchor, String replacementText) {
        return new AnchoredEditOperation(EditAction.REPLACE_RANGE, anchor, anchor, replacementText);
    }

    /**
     * 构造在指定锚点行之后插入新内容的操作
     */
    public static AnchoredEditOperation insertAfter(LineAnchor anchor, String insertedText) {
        return new AnchoredEditOperation(EditAction.INSERT_AFTER, anchor, anchor, insertedText);
    }

    /**
     * 构造删除连续闭区间行的编辑操作
     */
    public static AnchoredEditOperation deleteRange(LineAnchor startAnchor, LineAnchor endAnchor) {
        return new AnchoredEditOperation(EditAction.DELETE_RANGE, startAnchor, endAnchor, "");
    }

    public EditAction action() {
        return action;
    }

    public LineAnchor startAnchor() {
        return startAnchor;
    }

    public LineAnchor endAnchor() {
        return endAnchor;
    }

    public String replacementText() {
        return replacementText;
    }
}
