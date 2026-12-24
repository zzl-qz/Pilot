package com.pilot.core.verify;

import com.pilot.kit.util.Copies;

/**
 * 单条结构化测试或编译失败定位信息
 */
public record TestFailureDetail(String suiteName, String testName, String filePath, int lineNumber, String message) {

    /** 构造时顺手裁掉空白、把路径分隔符统一成正斜杠，行号兜底不小于 0 */
    public TestFailureDetail {
        suiteName = Copies.trimmed(suiteName);
        testName = Copies.trimmed(testName);
        filePath = Copies.trimmed(filePath).replace('\\', '/');
        lineNumber = Math.max(0, lineNumber);
        message = Copies.trimmed(message);
    }

    /**
     * 生成可供账本与提示词直接复用的单行失败摘要
     */
    public String formatSummary() {
        String identity = formatIdentity();
        String location = formatLocation();
        String header = combineHeader(identity, location);
        if (message.isEmpty()) {
            return header;
        }
        return header.isEmpty() ? message : header + ": " + message;
    }

    /** 拼出“套件#用例”标识，缺哪边就只保留另一边 */
    private String formatIdentity() {
        if (suiteName.isEmpty()) {
            return testName;
        }
        return testName.isEmpty() ? suiteName : suiteName + "#" + testName;
    }

    /** 拼出“文件路径:行号”定位串，没有行号就不带冒号 */
    private String formatLocation() {
        if (filePath.isEmpty()) {
            return "";
        }
        return lineNumber > 0 ? filePath + ":" + lineNumber : filePath;
    }

    /** 把用例标识和文件位置合到一起，两个都有时把位置放进括号 */
    private static String combineHeader(String identity, String location) {
        if (identity.isEmpty()) {
            return location;
        }
        return location.isEmpty() ? identity : identity + " (" + location + ")";
    }
}
