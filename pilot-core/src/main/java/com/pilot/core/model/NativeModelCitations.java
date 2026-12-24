package com.pilot.core.model;

import java.net.URI;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * 原生模型引用共用的链接筛选、去重与 Markdown 来源列表格式化工具
 */
final class NativeModelCitations {

    private NativeModelCitations() {
    }

    // 仅接收干净的 http/https 链接（拒绝带账号信息或非法协议的 URL），按 ASCII URL 去重
    static void add(String rawUrl, String title, Map<String, String> citations) {
        try {
            URI citation = URI.create(rawUrl);
            String scheme = citation.getScheme();
            if (citation.getHost() != null && citation.getUserInfo() == null
                    && ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
                String url = citation.toASCIIString();
                citations.putIfAbsent(url, title.isBlank() ? url : title);
            }
        } catch (IllegalArgumentException ignored) {
            // 忽略服务端返回的无效引用地址
        }
    }

    // 把收集到的引用追加成 Markdown 列表（转义方括号和换行避免破坏链接语法）
    static void append(StringBuilder text, Map<String, String> citations, UnaryOperator<String> formatUrl) {
        if (citations.isEmpty()) return;
        text.append("\n\n来源：\n");
        citations.forEach((url, title) -> text.append("- [")
                .append(title.replace("[", "\\[").replace("]", "\\]").replace("\n", " "))
                .append("](")
                .append(formatUrl.apply(url))
                .append(")\n"));
    }
}
