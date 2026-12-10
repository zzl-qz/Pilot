// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.verify;

import com.pilot.kit.util.Copies;

/**
 * 单条结构化测试或编译失败定位信息。
 */
public record TestFailureDetail(String suiteName, String testName, String filePath, int lineNumber, String message) {
    public TestFailureDetail {
        suiteName = Copies.trimmed(suiteName);
        testName = Copies.trimmed(testName);
        filePath = Copies.trimmed(filePath).replace('\\', '/');
        lineNumber = Math.max(0, lineNumber);
        message = Copies.trimmed(message);
    }

    /**
     * 生成可供账本与提示词直接复用的单行失败摘要。
     *
     * <p>示例：{@code String line = detail.formatSummary();}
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

    private String formatIdentity() {
        if (suiteName.isEmpty()) {
            return testName;
        }
        return testName.isEmpty() ? suiteName : suiteName + "#" + testName;
    }

    private String formatLocation() {
        if (filePath.isEmpty()) {
            return "";
        }
        return lineNumber > 0 ? filePath + ":" + lineNumber : filePath;
    }

    private static String combineHeader(String identity, String location) {
        if (identity.isEmpty()) {
            return location;
        }
        return location.isEmpty() ? identity : identity + " (" + location + ")";
    }
}
