package com.pilot.server.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.server.agent.PreFlightLocator.Candidate;
import com.pilot.server.agent.PreFlightModels.Anchor;
import com.pilot.server.agent.PreFlightModels.AnchorHits;
import com.pilot.server.agent.PreFlightModels.AnchorKind;
import com.pilot.server.agent.PreFlightModels.ContentHit;
import com.pilot.server.agent.PreFlightModels.ScanContext;
import com.pilot.server.agent.PreFlightModels.WorkspaceScope;

import lombok.Getter;

/**
 * 给候选文件排顺序。同一个词的长短写法只算一次，不同线索指向同一个文件时才加分。
 */
final class PreFlightScorer {

    static final int COOCCURRENCE_FILE_BONUS = 20; // 同文件多语义组共现加分
    static final int SCOPE_IN_BONUS = 20; // 命中用户指定子应用作用域加分
    static final int SIBLING_SCORE_DIVISOR = 3; // 兄弟子应用降权除数
    static final int PROD_CODE_BONUS = 15; // 生产源码相对测试/文档的额外加分

    private static final int PURE_SEMANTIC_MIN_TOP_SCORE = 70; // 纯语义模式最高分门禁阈值
    private static final int RARE_DF_THRESHOLD = 5; // 稀缺命中文档频次上限
    private static final int MIN_RARE_LITERAL_LEN = 4; // 稀缺代码字面量最小长度
    private static final int RARE_LITERAL_BONUS = 20; // 稀缺源码字面量加分
    private static final int CONCENTRATION_MAX_FILES = 8; // 豁免中位数集中度检验的候选数上限
    private static final double CONCENTRATION_MARGIN = 1.2; // 最高分相对中位数的最低倍比
    private static final int COOCCURRENCE_DIR_BONUS = 8; // 同目录协作文件共现单步加分
    private static final int MAX_DIR_COOCCURRENCE_BONUS = 24; // 同目录共现加分上限
    private static final double STRUCTURAL_MULTIPLIER = 1.4; // 结构化上下文倍率
    private static final int RARE_DOMAIN_STRUCTURAL_BONUS = 21; // 稀缺领域词命中结构化上下文加分

    private PreFlightScorer() {
    }

    /** 把各个关键词的搜索结果按文件汇总，来自不同线索的命中可以互相印证。 */
    static void scoreContentHits(ScanContext base, List<Anchor> contentAnchors, Map<String, AnchorHits> hitsByAnchor,
        Map<String, Anchor> keys) {
        Map<String, Anchor> byText = new HashMap<>();
        for (Anchor anchor : contentAnchors) {
            byText.put(anchor.getText(), anchor);
        }
        Map<String, List<MatchedAnchor>> matchesByFile = collectFileMatches(base, byText, hitsByAnchor, keys);
        Map<String, Set<String>> fileGroups = new LinkedHashMap<>();
        Map<String, Set<String>> dirGroups = new LinkedHashMap<>();

        // 1. 按语义组合并单文件内命中并计算同文件多组共现加分
        for (Map.Entry<String, List<MatchedAnchor>> entry : matchesByFile.entrySet()) {
            String path = entry.getKey();
            Map<String, GroupHit> groups = collapseSemanticGroups(path, entry.getValue(), base.getScope());
            int total = 0;
            LinkedHashSet<String> reasonSet =
                base.getState().getReasons().computeIfAbsent(path, ignored -> new LinkedHashSet<>());
            for (GroupHit groupHit : groups.values()) {
                total += groupHit.getScore();
                reasonSet.add(groupHit.getReason());
            }
            if (groups.size() >= 2) {
                total += (groups.size() - 1) * COOCCURRENCE_FILE_BONUS;
            }
            base.getState().getScores().merge(path, total, Integer::sum);
            if (PreFlightModels.isTestOrDocPath(path)) continue;
            fileGroups.put(path, groups.keySet());
            String dir = PreFlightModels.parentDirOf(path);
            if (!dir.isEmpty()) {
                dirGroups.computeIfAbsent(dir, ignored -> new LinkedHashSet<>()).addAll(groups.keySet());
            }
        }

        // 2. 对同目录协作源码施加跨文件语义组共现加分
        applyDirectoryCooccurrenceBonus(base.getState().getScores(), fileGroups, dirGroups);
    }

    /** 纯中文/字面量模式低置信弃权门禁：无强路径/标识符命中时，须满足最高分阈值与集中度边际。 */
    static boolean passesPureSemanticGate(Map<String, Integer> scores, Set<String> excluded) {
        List<Integer> values = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : scores.entrySet()) {
            // 已经看过的文件不会再推荐，也不能用它们的高分决定是否值得推荐。
            if (entry.getValue() > 0 && !excluded.contains(entry.getKey())) {
                values.add(entry.getValue());
            }
        }
        if (values.isEmpty()) {
            return false;
        }
        Collections.sort(values);
        int topScore = values.getLast();
        if (topScore < PURE_SEMANTIC_MIN_TOP_SCORE) {
            return false;
        }
        int count = values.size();
        if (count <= CONCENTRATION_MAX_FILES) {
            return true;
        }
        // 太多文件都命中时，第一名需要明显高于中间水平，免得随便挑一个。
        double median =
            count % 2 == 1 ? values.get(count / 2) : (values.get(count / 2 - 1) + values.get(count / 2)) / 2.0;
        return topScore >= median * CONCENTRATION_MARGIN;
    }

    /** 同分时再看用户给出的路径和项目范围，最后按路径排，保证顺序稳定。 */
    static List<Candidate> rankCandidates(Map<String, Integer> scores, Map<String, LinkedHashSet<String>> reasons,
        Set<String> excluded, List<Anchor> anchors, WorkspaceScope scope, int maxCandidates) {
        // 生产源码在已达标候选中略优于测试/文档，避免多个单测文件挤掉核心实现文件
        for (String path : List.copyOf(scores.keySet())) {
            int current = scores.getOrDefault(path, 0);
            if (current >= PreFlightLocator.MIN_SCORE && !PreFlightModels.isTestOrDocPath(path)) {
                scores.merge(path, PROD_CODE_BONUS, Integer::sum);
            }
            if (scope.isScoped() && scope.isInTarget(path) && current > 0) {
                scores.merge(path, SCOPE_IN_BONUS, Integer::sum);
            }
        }
        List<Anchor> paths = anchors.stream().filter(a -> a.getKind() == AnchorKind.PATH).toList();
        return scores.entrySet().stream()
            .filter(entry -> entry.getValue() >= PreFlightLocator.MIN_SCORE && !excluded.contains(entry.getKey()))
            .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(e -> scopePriority(e.getKey(), scope))
                .thenComparingInt(e -> pathPriority(e.getKey(), paths)).thenComparingInt(Map.Entry::getValue).reversed()
                .thenComparing(Map.Entry::getKey))
            .limit(maxCandidates)
            .map(entry -> new Candidate(entry.getKey(), entry.getValue(), formatReasons(reasons.get(entry.getKey()))))
            .toList();
    }

    /** 先去掉散布在太多文件里的词，再看剩下的词能指向哪些文件。 */
    private static Map<String, List<MatchedAnchor>> collectFileMatches(ScanContext base, Map<String, Anchor> byText,
        Map<String, AnchorHits> hitsByAnchor, Map<String, Anchor> keys) {
        Map<String, List<MatchedAnchor>> matchesByFile = new LinkedHashMap<>();
        for (Map.Entry<String, AnchorHits> entry : hitsByAnchor.entrySet()) {
            Anchor anchor = byText.get(entry.getKey());
            AnchorHits anchorHits = entry.getValue();
            if (anchor == null || anchorHits == null || anchorHits.getFiles().isEmpty()
                || anchorHits.getDocumentFrequency() > PreFlightModels.maxFilesForAnchor(anchor)) {
                continue;
            }
            collectAnchorFileHits(base, anchor, anchorHits, keys, matchesByFile);
        }
        return matchesByFile;
    }

    /** 收集一个词在各文件中的命中位置，同时挑出可以继续搜索的翻译键。 */
    private static void collectAnchorFileHits(ScanContext base, Anchor anchor, AnchorHits anchorHits,
        Map<String, Anchor> keys, Map<String, List<MatchedAnchor>> matchesByFile) {
        for (Map.Entry<String, ContentHit> fileHit : anchorHits.getFiles().entrySet()) {
            String path = fileHit.getKey();
            if (base.getExcluded().contains(path)) continue;
            ContentHit hit = fileHit.getValue();
            // 找到页面文案后，代码里可能只引用了对应的翻译键。
            if (!hit.getTranslationKey().isEmpty()) {
                PreFlightAnchorExtractor.addAnchor(keys, hit.getTranslationKey(), AnchorKind.IDENTIFIER,
                    PreFlightModels.TIER_IDENTIFIER, null);
            }
            // 其他应用恰好有同名标识符，不足以说明这次已经找对方向。
            if (!base.getScope().isSiblingApp(path) && (anchor.getKind() == AnchorKind.IDENTIFIER
                || isRareCodeLiteral(anchor, path, anchorHits.getDocumentFrequency()))) {
                base.getState().markStrongAnchorMatched();
            }
            matchesByFile.computeIfAbsent(path, ignored -> new ArrayList<>())
                .add(new MatchedAnchor(anchor, hit, anchorHits.getDocumentFrequency()));
        }
    }

    /** 同一业务词的不同写法合起来只计一次分，留下最有说服力的一条原因。 */
    private static Map<String, GroupHit> collapseSemanticGroups(String path, List<MatchedAnchor> matches,
        WorkspaceScope scope) {
        Map<String, GroupHit> grouped = new LinkedHashMap<>();
        for (MatchedAnchor match : matches) {
            String key = resolveSubsumedGroupKey(match, matches);
            int score = singleHitScore(path, match, scope);
            String reason = "命中 " + match.getAnchor().getText() + " (L" + match.getHit().getLine() + ")";
            GroupHit existing = grouped.get(key);
            if (existing == null || score > existing.getScore()) {
                grouped.put(key, new GroupHit(score, reason));
            }
        }
        return grouped;
    }

    /** 同时搜到长词和包含在其中的短词时，归到较长的那一组。 */
    private static String resolveSubsumedGroupKey(MatchedAnchor current, List<MatchedAnchor> allMatches) {
        String key = current.getAnchor().getGroupKey();
        if (current.getAnchor().getKind() != AnchorKind.DOMAIN_TERM) {
            return key;
        }
        String best = key;
        for (MatchedAnchor other : allMatches) {
            if (other.getAnchor().getKind() != AnchorKind.DOMAIN_TERM) continue;
            String otherKey = other.getAnchor().getGroupKey();
            if (otherKey.length() > best.length() && otherKey.contains(best)) best = otherKey;
        }
        return best;
    }

    /** 同一个词出现在源码、测试和说明文档里，对定位实现的帮助不同。 */
    private static int singleHitScore(String path, MatchedAnchor match, WorkspaceScope scope) {
        boolean isDoc = PreFlightModels.isDocOrReportPath(path);
        boolean isTest = PreFlightModels.isTestPath(path);
        int baseWeight = isDoc ? Math.max(10, match.getAnchor().getWeight() / 3) : match.getAnchor().getWeight();
        boolean structuralBoost = match.getHit().isStructural() && !isTest;
        int score = structuralBoost ? (int)Math.round(baseWeight * STRUCTURAL_MULTIPLIER) : baseWeight;
        // 很少出现的业务词刚好落在接口说明等位置时，比普通文字命中更有用。
        if (!isDoc && !isTest && match.getAnchor().getKind() == AnchorKind.DOMAIN_TERM && structuralBoost
            && match.getDf() <= RARE_DF_THRESHOLD) {
            score += RARE_DOMAIN_STRUCTURAL_BONUS;
        }
        if (!isTest && isRareCodeLiteral(match.getAnchor(), path, match.getDf())) {
            score += RARE_LITERAL_BONUS;
        }
        // 其他应用的同名内容也可以参考，但不能抢在目标应用前面。
        if (scope.isSiblingApp(path)) {
            score = Math.max(10, score / SIBLING_SCORE_DIVISOR);
        }
        return score;
    }

    private static boolean isRareCodeLiteral(Anchor anchor, String path, int df) {
        return anchor.getKind() == AnchorKind.LITERAL && anchor.getText().length() >= MIN_RARE_LITERAL_LEN
            && df <= RARE_DF_THRESHOLD && !PreFlightModels.isDocOrReportPath(path);
    }

    /** 相邻文件各自命中了不同线索时，给整个目录里的相关实现适当加分。 */
    private static void applyDirectoryCooccurrenceBonus(Map<String, Integer> scores,
        Map<String, Set<String>> fileGroups, Map<String, Set<String>> dirGroups) {
        for (Map.Entry<String, Set<String>> entry : fileGroups.entrySet()) {
            String path = entry.getKey();
            String dir = PreFlightModels.parentDirOf(path);
            Set<String> allInDir = dirGroups.get(dir);
            if (allInDir == null || allInDir.size() <= entry.getValue().size()) {
                continue;
            }
            int extra = countNonOverlappingGroups(allInDir, entry.getValue());
            if (extra > 0) {
                scores.merge(path, Math.min(MAX_DIR_COOCCURRENCE_BONUS, extra * COOCCURRENCE_DIR_BONUS), Integer::sum);
            }
        }
    }

    private static int countNonOverlappingGroups(Set<String> allInDir, Set<String> ownGroups) {
        int extra = 0;
        for (String candidateGroup : allInDir) {
            if (!groupOverlaps(candidateGroup, ownGroups)) extra++;
        }
        return extra;
    }

    /** 两个词相同或互相包含时，不能算另一条独立线索。 */
    private static boolean groupOverlaps(String candidate, Set<String> ownGroups) {
        for (String own : ownGroups) {
            if (own.equals(candidate) || own.contains(candidate) || candidate.contains(own)) {
                return true;
            }
        }
        return false;
    }

    private static int scopePriority(String display, WorkspaceScope scope) {
        if (!scope.isScoped()) {
            return 0;
        }
        if (scope.isInTarget(display)) {
            return 2;
        }
        return scope.isSiblingApp(display) ? 0 : 1;
    }

    /** 用户写出的完整路径优先，其次才是能和报错行号对应上的路径末尾。 */
    private static int pathPriority(String display, List<Anchor> paths) {
        int priority = 0;
        for (Anchor path : paths) {
            if (display.equals(path.getText())) {
                return 3;
            }
            if (path.getLine() != null && path.getText().contains("/") && display.endsWith("/" + path.getText())) {
                priority = PreFlightModels.isTestOrDocPath(display) ? 1 : 2;
            }
        }
        return priority;
    }

    /** 提示里只举两条理由，把余下的位置留给别的候选文件。 */
    private static String formatReasons(LinkedHashSet<String> items) {
        if (items == null || items.isEmpty()) {
            return "相关候选";
        }
        return items.stream().limit(2).reduce((a, b) -> a + "、" + b).orElse("相关候选");
    }

    @Getter
    private static class MatchedAnchor {

        private final Anchor anchor; // 命中的锚点
        private final ContentHit hit; // 代表性行命中详情
        private final int df; // 锚点有效文档频次

        private MatchedAnchor(Anchor anchor, ContentHit hit, int df) {
            this.anchor = anchor;
            this.hit = hit;
            this.df = df;
        }
    }

    @Getter
    private static class GroupHit {

        private final int score; // 该语义组在当前文件内的最高得分
        private final String reason; // 展示给模型的代表性理由

        private GroupHit(int score, String reason) {
            this.score = score;
            this.reason = reason;
        }
    }
}
