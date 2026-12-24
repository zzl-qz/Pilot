package com.pilot.core.tool.search;

import com.pilot.core.tool.search.WebSearchModels.ProviderOutcome;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.tool.search.WebSearchTool.SearchReport;

import java.util.ArrayList;
import java.util.List;

/**
 * 联网搜索结果 Markdown 文本与空结果/失败诊断报告渲染器
 */
final class WebSearchFormatter {

    private static final String CONFIG_HINT =
            "建议：可在「设置 → 搜索」配置博查/Tavily/Brave/Serper/Exa 搜索 API 密钥，或检查网络代理与本机 SearXNG 状态。"; // 无可用源时的配置建议

    private WebSearchFormatter() {
    }

    static String buildFallbackNotice(String activeLabel, List<ProviderOutcome> earlier) {
        List<String> reasons = new ArrayList<>();
        for (ProviderOutcome outcome : earlier) {
            String detail = summarizeFailure(outcome);
            reasons.add(outcome.sourceLabel() + (detail.isEmpty() ? "无结果" : "：" + detail));
        }
        return "已自动回退到 " + activeLabel + "（" + String.join("；", reasons) + "）";
    }

    static String formatSuccess(ProviderOutcome outcome, List<String> warnings, boolean fallbackUsed) {
        StringBuilder out = new StringBuilder();
        out.append("搜索来源: ").append(outcome.sourceLabel());
        if (fallbackUsed) {
            out.append("（自动回退）");
        }
        out.append("\n\n");

        appendBulletSection(out, "直接回答:\n", outcome.answers());
        appendBulletSection(out, "知识摘要:\n", outcome.infoboxes());

        List<SearchHit> hits = outcome.hits();
        for (int i = 0; i < hits.size(); i++) {
            SearchHit hit = hits.get(i);
            String title = hit.title().isEmpty() ? "(无标题)" : hit.title();
            out.append(i + 1).append(". ");
            if (!hit.url().isEmpty()) {
                out.append('[').append(escapeMarkdownText(title)).append("](")
                        .append(escapeMarkdownUrl(hit.url())).append(')');
            } else {
                out.append(title);
            }
            String meta = formatHitMeta(hit);
            if (!meta.isEmpty()) out.append(" · ").append(meta);
            out.append('\n');
            if (!hit.snippet().isEmpty()) out.append("   ").append(hit.snippet()).append('\n');
            out.append('\n');
        }

        if (!outcome.suggestions().isEmpty()) {
            out.append("相关搜索建议: ").append(String.join(" / ", outcome.suggestions())).append('\n');
        }
        if (!warnings.isEmpty()) {
            out.append("诊断提示: ").append(String.join("；", warnings)).append('\n');
        }
        return out.toString().stripTrailing();
    }

    static SearchReport buildNoResultReport(List<WebSearchProvider> plan, List<String> tried,
            List<ProviderOutcome> outcomes, WebSearchConfig config, long elapsedMs) {
        List<String> allWarnings = new ArrayList<>();
        boolean anySuccessResponse = false;
        for (ProviderOutcome outcome : outcomes) {
            allWarnings.addAll(outcome.warnings());
            if (outcome.error() == null) {
                anySuccessResponse = true;
            }
        }

        // 单一 SearXNG 模式保持既有确定性错误文案，兼容旧调用与测试
        if (plan.size() == 1 && plan.get(0) == WebSearchProvider.SEARXNG && outcomes.size() == 1) {
            ProviderOutcome only = outcomes.get(0);
            if (only.error() != null) {
                return new SearchReport(false, only.sourceId(), only.sourceLabel(), List.copyOf(tried), List.of(),
                        List.of(), List.of(), List.of(), List.copyOf(allWarnings), only.error(),
                        "ERROR: " + only.error(), elapsedMs);
            }
            StringBuilder msg = new StringBuilder("未找到网页结果。");
            if (!only.warnings().isEmpty()) {
                msg.append("\n诊断提示: ").append(String.join("；", only.warnings()));
            }
            if (!only.suggestions().isEmpty()) {
                msg.append("\n相关搜索建议: ").append(String.join(" / ", only.suggestions()));
            }
            return new SearchReport(true, only.sourceId(), only.sourceLabel(), List.copyOf(tried), List.of(),
                    List.of(), List.of(), only.suggestions(), List.copyOf(allWarnings), null,
                    msg.toString(), elapsedMs);
        }

        List<String> summaryParts = new ArrayList<>();
        List<String> suggestions = new ArrayList<>();
        for (ProviderOutcome outcome : outcomes) {
            String detail = summarizeFailure(outcome);
            summaryParts.add(outcome.sourceLabel() + "（" + (detail.isEmpty() ? "返回 0 条结果" : detail) + "）");
            collectUniqueSuggestions(outcome.suggestions(), suggestions, 5);
        }

        if (anySuccessResponse) {
            StringBuilder text = new StringBuilder("未找到网页结果。\n已尝试来源: ").append(String.join("；", summaryParts));
            if (!suggestions.isEmpty()) {
                text.append("\n相关搜索建议: ").append(String.join(" / ", suggestions));
            }
            if (!config.hasApiKey(config.provider()) && config.configuredApiProviders().isEmpty()) {
                text.append('\n').append(CONFIG_HINT);
            }
            return new SearchReport(true, "", "", List.copyOf(tried), List.of(), List.of(), List.of(),
                    suggestions, List.copyOf(allWarnings), null, text.toString(), elapsedMs);
        }

        String error = "所有搜索来源均不可用：" + String.join("；", summaryParts) + "。" + CONFIG_HINT;
        return new SearchReport(false, "", "", List.copyOf(tried), List.of(), List.of(), List.of(),
                suggestions, List.copyOf(allWarnings), error, "ERROR: " + error, elapsedMs);
    }

    private static void appendBulletSection(StringBuilder out, String heading, List<String> items) {
        if (items.isEmpty()) return;
        out.append(heading);
        for (String item : items) {
            out.append("- ").append(item).append('\n');
        }
        out.append('\n');
    }

    private static String formatHitMeta(SearchHit hit) {
        StringBuilder meta = new StringBuilder();
        if (!hit.publishedDate().isEmpty()) meta.append(hit.publishedDate());
        if (hit.engines().isEmpty()) return meta.toString();
        if (!meta.isEmpty()) meta.append(" · ");
        return meta.append(String.join(", ", hit.engines())).toString();
    }

    private static void collectUniqueSuggestions(List<String> source, List<String> target, int limit) {
        for (String item : source) {
            if (target.size() >= limit) return;
            if (!target.contains(item)) target.add(item);
        }
    }

    private static String summarizeFailure(ProviderOutcome outcome) {
        if (outcome.error() != null && !outcome.error().isBlank()) {
            return outcome.error();
        }
        if (!outcome.warnings().isEmpty()) {
            return String.join("；", outcome.warnings());
        }
        return "";
    }

    private static String escapeMarkdownText(String text) {
        return text.replace("[", "\\[").replace("]", "\\]");
    }

    private static String escapeMarkdownUrl(String url) {
        return url.replace(" ", "%20").replace("(", "%28").replace(")", "%29");
    }
}
