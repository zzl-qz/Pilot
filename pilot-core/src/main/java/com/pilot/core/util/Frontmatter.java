package com.pilot.core.util;

import com.pilot.kit.util.Checks;
import org.yaml.snakeyaml.LoaderOptions;

import java.util.List;

/**
 * Markdown 头部 YAML frontmatter 的分隔与安全加载参数
 * <p>
 * 技能说明与代理定义来自用户可写目录，两边统一按 {@code ---} 拆出头部，
 * 再限制 YAML 别名、嵌套深度与码点上限，避免恶意文件拖垮解析器。
 */
public final class Frontmatter {

    public static final int MAX_HEADER_CHARS = 16_384; // 头部长度上限，供技能与代理定义解析共享

    private Frontmatter() {
    }

    /**
     * 拆分后的头部行与正文（正文已裁剪首尾空白）
     */
    public record Split(List<String> headerLines, String body) {
    }

    /**
     * 去掉 BOM，要求首行是 {@code ---} 且存在结束分隔符；label 用于错误信息
     */
    public static Split split(String text, String label) {
        // 先剥掉 Windows 编辑器可能带上的 UTF-8 BOM，再检查首行是不是 ---
        String normalized = text == null ? "" : text;
        if (normalized.startsWith("\ufeff")) {
            normalized = normalized.substring(1);
        }
        List<String> lines = normalized.lines().toList();
        Checks.isTrue(!lines.isEmpty() && "---".equals(lines.getFirst().strip()),
                label + " 必须以 --- 开头声明 frontmatter");

        // 向下找配对的结束 ---，切出中间 YAML 头部行和后面的正文
        int end = -1;
        for (int i = 1; i < lines.size(); i++) {
            if ("---".equals(lines.get(i).strip())) {
                end = i;
                break;
            }
        }
        Checks.isTrue(end >= 0, "frontmatter 缺少结束分隔符 ---");
        return new Split(List.copyOf(lines.subList(1, end)),
                String.join("\n", lines.subList(end + 1, lines.size())).strip());
    }

    /**
     * 不可信 frontmatter 的 YAML 安全参数：禁止重复键并限制别名、嵌套深度与码点上限
     */
    public static LoaderOptions loaderOptions(int codePointLimit) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(20);
        options.setNestingDepthLimit(20);
        options.setCodePointLimit(codePointLimit);
        return options;
    }
}
