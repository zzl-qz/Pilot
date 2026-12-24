package com.pilot.core.lint;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 单次运行内的同目录导出名提示器：每个生产源码文件只提示一次，
 * 整轮最多提示 {@link #MAX_FILES} 个文件，避免反复提醒把模型拖进改写循环
 */
public class SiblingHints {

    public static final int MAX_FILES = 8; // 单轮最多提示的生产源码文件数
    static final String TAIL = "只供对照。业务域或量纲对不上就不要引用，也不要为此新建包装或反复改写。每个文件本轮只提示一次。"; // 附在提示末尾的防过度复用边界说明

    private final Set<String> seen = new LinkedHashSet<>(); // 本轮已扫描过的相对路径集合
    private int shown; // 本轮已发出提示的文件计数

    /**
     * 为本批改动附上尚未提示过的同目录名字；无可提示内容时返回空串，不影响写入工具成败
     */
    public synchronized String note(Path workspace, List<String> changedPaths) {
        if (workspace == null || changedPaths == null || changedPaths.isEmpty() || shown >= MAX_FILES) {
            return "";
        }
        // 逐个处理本批改动的生产源码：去重并受限于单轮最多 MAX_FILES 个文件
        StringBuilder body = new StringBuilder();
        for (String path : changedPaths) {
            if (shown >= MAX_FILES) {
                break;
            }
            String key = path == null ? "" : path.replace('\\', '/').strip();
            if (key.isEmpty() || !seen.add(key) || !SourceFiles.isProductionSource(key)) {
                continue;
            }
            String names = SiblingNames.describe(workspace, key);
            if (names.isBlank()) {
                continue;
            }
            if (!body.isEmpty()) {
                body.append('\n');
            }
            body.append(key).append(" 的同目录已有 ").append(names);
            shown++;
        }
        if (body.isEmpty()) {
            return "";
        }
        return "\n\n[同目录已有名字]\n" + body + "\n" + TAIL;
    }
}
