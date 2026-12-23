package com.pilot.server.run;

import java.util.Arrays;
import java.util.List;

import com.pilot.core.util.WireEnum;

/** 目标核验器返回的决策结论；枚举名与顺序均与核验工具 schema 的 decision 定义一致。 */
public enum ReviewDecision implements WireEnum {
    COMPLETE,
    CONTINUE,
    WAIT,
    NEED_INPUT,
    BLOCKED,
    IMPOSSIBLE;

    /** 返回按 schema 顺序排列的全部决策名称。 */
    public static List<String> names() {
        return Arrays.stream(values()).map(Enum::name).toList();
    }

    /** 这些结论会中止自动推进，并原样记为执行阶段。 */
    public static boolean stops(String decision) {
        return WireEnum.in(decision, WAIT, NEED_INPUT, BLOCKED, IMPOSSIBLE);
    }
}
