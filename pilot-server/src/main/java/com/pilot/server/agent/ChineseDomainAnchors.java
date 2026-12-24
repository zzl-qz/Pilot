package com.pilot.server.agent;

import static com.pilot.server.agent.ChineseDomainLexicon.ABBREVIATION_PREFIXES;
import static com.pilot.server.agent.ChineseDomainLexicon.CLAUSE_DELIMITERS;
import static com.pilot.server.agent.ChineseDomainLexicon.GENERIC_SUBTERMS;
import static com.pilot.server.agent.ChineseDomainLexicon.MAX_COMPOUND_LEN;
import static com.pilot.server.agent.ChineseDomainLexicon.MIN_TERM_LEN;
import static com.pilot.server.agent.ChineseDomainLexicon.MIXED_ASCII_STOP_WORDS;
import static com.pilot.server.agent.ChineseDomainLexicon.findBodyClauseStart;
import static com.pilot.server.agent.ChineseDomainLexicon.isAsciiLetter;
import static com.pilot.server.agent.ChineseDomainLexicon.isHan;
import static com.pilot.server.agent.ChineseDomainLexicon.isMixedBoundaryBlockChar;
import static com.pilot.server.agent.ChineseDomainLexicon.isMixedTechPhrase;
import static com.pilot.server.agent.ChineseDomainLexicon.isStopTerm;
import static com.pilot.server.agent.ChineseDomainLexicon.splitSpanByStopWords;
import static com.pilot.server.agent.ChineseDomainLexicon.startsWithGenericSubterm;
import static com.pilot.server.agent.ChineseDomainLexicon.startsWithScopeChar;
import static com.pilot.server.agent.ChineseDomainLexicon.stripScopePrefix;
import static com.pilot.server.agent.ChineseDomainLexicon.trimGlueChars;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import lombok.Getter;

/**
 * 面向中文模糊需求描述的领域词提取与结构化命中上下文识别器。
 * 采用纯线性字符扫描（零回溯正则），剥离指令动词、虚词与泛化工程词，按 TF、跨子句分布、
 * 复合词特异度与正文权重排序去重，产出 2–6 字高辨识度业务领域词。
 */
final class ChineseDomainAnchors {

    private static final int SCORE_LEN_4_PRIMARY = 30; // 4 字主词基础分
    private static final int SCORE_LEN_3_PRIMARY = 26; // 3 字主词基础分
    private static final int SCORE_LEN_2_PRIMARY = 22; // 2 字主词基础分
    private static final int SCORE_LEN_5_PRIMARY = 20; // 5 字主词基础分
    private static final int SCORE_LEN_6_PRIMARY = 18; // 6 字主词基础分
    private static final int SCORE_DERIVED_SUBTERM = 12; // 派生子词基础分
    private static final int TF_REPEAT_BONUS = 10; // 重复出现单步加分
    private static final int MAX_TF_BONUS_STEPS = 3; // 词频加分最大步数
    private static final int CLAUSE_SPREAD_BONUS = 6; // 跨子句分布单步加分
    private static final int MAX_SPREAD_BONUS_STEPS = 2; // 跨子句加分最大步数
    private static final int BODY_CLAUSE_BONUS = 10; // 处于正文/分点子句加分

    record DomainTerm(String text, String groupKey) {
    }

    @Getter
    private static class HanSpan {

        private final String text; // 连续中文片段
        private final boolean inBodyClause; // 是否处于分点或冒号正文区
        private final int clauseIndex; // 所在子句序号

        private HanSpan(String text, boolean inBodyClause, int clauseIndex) {
            this.text = text;
            this.inBodyClause = inBodyClause;
            this.clauseIndex = clauseIndex;
        }
    }

    @FunctionalInterface
    private interface TermSink {
        void accept(String text, String groupKey, boolean primary, boolean abbreviationExpansion);
    }

    @Getter
    private static class TermCandidate {

        private final String text; // 候选领域词文本
        private final String groupKey; // 所属语义组标识
        private final int firstOrder; // 首次出现顺序（用于确定性 tie-break）
        private final boolean abbreviationExpansion; // 是否为简称到全称的扩展词
        private boolean primary; // 是否曾作为主词出现
        private boolean inBodyClause; // 是否出现在正文/分点子句
        private int occurrences; // 全篇出现次数
        private int lastClauseIndex = -1; // 上次出现的子句序号
        private int clauseSpread; // 覆盖的不同子句数

        private TermCandidate(String text, String groupKey, int firstOrder, boolean primary,
            boolean abbreviationExpansion) {
            this.text = text;
            this.groupKey = groupKey;
            this.firstOrder = firstOrder;
            this.primary = primary;
            this.abbreviationExpansion = abbreviationExpansion;
        }

        void record(boolean primaryHit, boolean bodyClause, int clauseIndex) {
            this.occurrences++;
            if (primaryHit) {
                this.primary = true;
            }
            if (bodyClause) {
                this.inBodyClause = true;
            }
            if (clauseIndex != this.lastClauseIndex) {
                this.lastClauseIndex = clauseIndex;
                this.clauseSpread++;
            }
        }

        int score() {
            int base = isMixedTechPhrase(text) ? SCORE_LEN_4_PRIMARY : baseSpecificityScore(text.length(), primary);
            int tfBonus = Math.min(Math.max(0, occurrences - 1), MAX_TF_BONUS_STEPS) * TF_REPEAT_BONUS;
            int spreadBonus = Math.min(Math.max(0, clauseSpread - 1), MAX_SPREAD_BONUS_STEPS) * CLAUSE_SPREAD_BONUS;
            int bodyBonus = inBodyClause ? BODY_CLAUSE_BONUS : 0;
            return base + tfBonus + spreadBonus + bodyBonus;
        }

        DomainTerm toDomainTerm() {
            return new DomainTerm(text, groupKey);
        }
    }

    private ChineseDomainAnchors() {
    }

    /** 从已剔除引号字面量的中文查询中全篇抽取候选词，排序并按语义组去重返回前 maxTerms 个。 */
    static List<DomainTerm> extract(String unquotedQuery, int maxTerms) {
        if (unquotedQuery == null || unquotedQuery.isBlank() || maxTerms <= 0) {
            return List.of();
        }
        Map<String, TermCandidate> candidates = new LinkedHashMap<>();
        int[] order = {0};

        // 1. 线性抽取紧邻的中英混合短语（如 PDF导出 / mail模板 / CRM商机）
        extractMixedTechHanPhrases(unquotedQuery, candidates, order);

        // 2. 扫描纯中文连续片段，按停用词切分并拆解 2–6 字业务复合词
        for (HanSpan span : extractHanSpans(unquotedQuery)) {
            TermSink sink = (text, groupKey, primary, abbrev) -> recordCandidate(candidates, order, text, groupKey,
                primary, abbrev, span);
            for (String fragment : splitSpanByStopWords(span.getText())) {
                collectTermsFromFragment(fragment, sink);
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }

        // 3. 按综合得分、主词优先与首次出现顺序排序，并按语义组预算截断
        List<TermCandidate> ranked = new ArrayList<>(candidates.values());
        ranked.sort(Comparator.comparingInt(TermCandidate::score).reversed()
            .thenComparing(Comparator.comparing(TermCandidate::isPrimary).reversed())
            .thenComparingInt(TermCandidate::getFirstOrder));
        return selectTopByGroup(ranked, maxTerms);
    }

    static boolean isStructuralHit(String displayPath, String lineContent, boolean inDocComment) {
        return ChineseDomainLexicon.isStructuralHit(displayPath, lineContent, inDocComment);
    }

    static boolean isI18nOrUiPath(String lowerPath) {
        return ChineseDomainLexicon.isI18nOrUiPath(lowerPath);
    }

    private static void recordCandidate(Map<String, TermCandidate> candidates, int[] order, String text,
        String groupKey, boolean primary, boolean abbreviationExpansion, HanSpan span) {
        TermCandidate existing = candidates.get(text);
        if (existing == null) {
            TermCandidate created = new TermCandidate(text, groupKey, order[0]++, primary, abbreviationExpansion);
            created.record(primary, span.isInBodyClause(), span.getClauseIndex());
            candidates.put(text, created);
            return;
        }
        // 仅主词或独立出现才累加 TF/子句分布，避免 4 字复合词派生尾词反向抬高泛化 2 字词得分
        if (primary || !existing.isPrimary()) {
            existing.record(primary, span.isInBodyClause(), span.getClauseIndex());
        }
    }

    private static List<DomainTerm> selectTopByGroup(List<TermCandidate> ranked, int maxTerms) {
        List<DomainTerm> selected = new ArrayList<>(Math.min(ranked.size(), maxTerms));
        Set<String> selectedTexts = new LinkedHashSet<>();
        Set<String> selectedGroups = new LinkedHashSet<>();
        for (TermCandidate c : ranked) {
            if (selected.size() < maxTerms && !c.isAbbreviationExpansion() && selectedGroups.add(c.getGroupKey())) {
                selected.add(c.toDomainTerm());
                selectedTexts.add(c.getText());
            }
        }
        for (TermCandidate c : ranked) {
            if (selected.size() < maxTerms && c.isAbbreviationExpansion() && selectedGroups.contains(c.getGroupKey())
                && selectedTexts.add(c.getText())) {
                selected.add(c.toDomainTerm());
            }
        }
        for (TermCandidate c : ranked) {
            if (selected.size() < maxTerms && selectedTexts.add(c.getText())) {
                selected.add(c.toDomainTerm());
            }
        }
        return List.copyOf(selected);
    }

    private static int baseSpecificityScore(int length, boolean primary) {
        if (!primary) {
            return SCORE_DERIVED_SUBTERM;
        }
        return switch (length) {
            case 4 -> SCORE_LEN_4_PRIMARY;
            case 3 -> SCORE_LEN_3_PRIMARY;
            case 2 -> SCORE_LEN_2_PRIMARY;
            case 5 -> SCORE_LEN_5_PRIMARY;
            default -> SCORE_LEN_6_PRIMARY;
        };
    }

    private static void extractMixedTechHanPhrases(String text, Map<String, TermCandidate> candidates, int[] order) {
        int bodyStart = findBodyClauseStart(text);
        int clauseIndex = 0;
        int len = text.length();
        int i = 0;
        while (i < len) {
            char ch = text.charAt(i);
            if (CLAUSE_DELIMITERS.indexOf(ch) >= 0) {
                clauseIndex++;
                i++;
                continue;
            }
            if (!isAsciiLetter(ch) || (i > 0 && isMixedBoundaryBlockChar(text.charAt(i - 1)))) {
                i++;
                continue;
            }
            int asciiEnd = i + 1;
            while (asciiEnd < len && (isAsciiLetter(text.charAt(asciiEnd))
                || (text.charAt(asciiEnd) >= '0' && text.charAt(asciiEnd) <= '9'))) {
                asciiEnd++;
            }
            int asciiLen = asciiEnd - i;
            if (asciiLen < 2 || asciiLen > 10 || asciiEnd >= len || !isHan(text.charAt(asciiEnd))) {
                i = asciiEnd;
                continue;
            }
            String ascii = text.substring(i, asciiEnd);
            int hanEnd = asciiEnd;
            while (hanEnd < len && isHan(text.charAt(hanEnd))) {
                hanEnd++;
            }
            if (!MIXED_ASCII_STOP_WORDS.contains(ascii.toLowerCase(Locale.ROOT))) {
                recordMixedCandidates(ascii, text.substring(asciiEnd, hanEnd), i >= bodyStart, clauseIndex, candidates,
                    order);
            }
            i = hanEnd;
        }
    }

    private static void recordMixedCandidates(String ascii, String rawHan, boolean inBody, int clauseIndex,
        Map<String, TermCandidate> candidates, int[] order) {
        List<String> frags = splitSpanByStopWords(rawHan);
        String han = frags.isEmpty() ? "" : trimGlueChars(frags.getFirst());
        if (han.length() < MIN_TERM_LEN || isStopTerm(han)) {
            return;
        }
        String primaryHan = han.length() <= 4 ? han : han.substring(0, 4);
        String phrase = ascii + primaryHan;
        String group = phrase.toLowerCase(Locale.ROOT);
        HanSpan span = new HanSpan(phrase, inBody, clauseIndex);
        recordCandidate(candidates, order, phrase, group, true, false, span);
        if (primaryHan.length() > 2 && !isStopTerm(primaryHan.substring(0, 2))) {
            recordCandidate(candidates, order, ascii + primaryHan.substring(0, 2), group, true, false, span);
        }
    }

    private static List<HanSpan> extractHanSpans(String text) {
        List<HanSpan> spans = new ArrayList<>();
        int bodyStart = findBodyClauseStart(text);
        int start = -1;
        int clauseIndex = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (isHan(ch)) {
                start = start < 0 ? i : start;
                continue;
            }
            addSpanIfLongEnough(spans, text, start, i, bodyStart, clauseIndex);
            start = -1;
            if (CLAUSE_DELIMITERS.indexOf(ch) >= 0) clauseIndex++;
        }
        addSpanIfLongEnough(spans, text, start, text.length(), bodyStart, clauseIndex);
        return spans;
    }

    private static void addSpanIfLongEnough(List<HanSpan> spans, String text, int start, int end, int bodyStart,
        int clauseIndex) {
        if (start < 0 || end - start < MIN_TERM_LEN) return;
        spans.add(new HanSpan(text.substring(start, end), start >= bodyStart, clauseIndex));
    }

    private static void collectTermsFromFragment(String raw, TermSink sink) {
        String frag = trimGlueChars(stripScopePrefix(raw));
        if (frag.length() < MIN_TERM_LEN || isStopTerm(frag)) {
            return;
        }
        int len = frag.length();
        if (len == MIN_TERM_LEN) {
            if (!GENERIC_SUBTERMS.contains(frag)) {
                sink.accept(frag, frag, true, false);
            }
            return;
        }
        if (len <= MAX_COMPOUND_LEN) {
            emitBoundedCompound(frag, sink);
            return;
        }
        emitLongPhraseCompounds(frag, sink);
    }

    private static void emitBoundedCompound(String compound, TermSink sink) {
        String group = compound;
        sink.accept(compound, group, true, false);
        addAbbreviationExpansion(compound, group, sink);
        int len = compound.length();
        if (len == 4) {
            addInformativeTail(compound.substring(2), group, false, sink);
        } else if (len == 5) {
            String tail3 = compound.substring(2);
            if (!isStopTerm(tail3) && !GENERIC_SUBTERMS.contains(tail3)) {
                sink.accept(tail3, group, true, false);
            }
        } else if (len == 6) {
            emitSixCharParts(compound, group, sink);
        }
    }

    private static void emitSixCharParts(String compound, String group, TermSink sink) {
        String head4 = compound.substring(0, 4);
        if (!isStopTerm(head4) && !startsWithScopeChar(head4)) {
            sink.accept(head4, head4, true, false);
            addAbbreviationExpansion(head4, head4, sink);
        }
        String tail4 = compound.substring(2);
        if (!isStopTerm(tail4) && !startsWithGenericSubterm(tail4)) {
            sink.accept(tail4, group, true, false);
        }
        String tail2 = compound.substring(4);
        addInformativeTail(tail2, tail2, true, sink);
    }

    private static void emitLongPhraseCompounds(String phrase, TermSink sink) {
        int len = phrase.length();
        String head4 = phrase.substring(0, 4);
        if (!isStopTerm(head4) && !startsWithScopeChar(head4)) {
            sink.accept(head4, head4, true, false);
            addAbbreviationExpansion(head4, head4, sink);
        }
        emitMidPhraseCompound(phrase, sink);
        String tail4 = phrase.substring(len - 4);
        if (!isStopTerm(tail4) && !startsWithGenericSubterm(tail4)) {
            sink.accept(tail4, tail4, true, false);
            addAbbreviationExpansion(tail4, tail4, sink);
        }
        addInformativeTail(phrase.substring(len - 2), tail4, false, sink);
    }

    private static void emitMidPhraseCompound(String phrase, TermSink sink) {
        if (phrase.length() < 10) return;
        String mid4 = phrase.substring(4, 8);
        if (isStopTerm(mid4) || startsWithScopeChar(mid4) || startsWithGenericSubterm(mid4)) return;
        sink.accept(mid4, mid4, true, false);
        addAbbreviationExpansion(mid4, mid4, sink);
    }

    private static void addAbbreviationExpansion(String compound, String group, TermSink sink) {
        if (compound.length() < 4) return;
        for (Map.Entry<String, String> entry : ABBREVIATION_PREFIXES.entrySet()) {
            String abbr = entry.getKey();
            if (!compound.startsWith(abbr)) continue;
            String expanded = entry.getValue() + compound.substring(abbr.length());
            if (expanded.length() <= MAX_COMPOUND_LEN) sink.accept(expanded, group, true, true);
            return;
        }
    }

    private static void addInformativeTail(String tail, String group, boolean primary, TermSink sink) {
        if (tail.length() >= MIN_TERM_LEN && !isStopTerm(tail) && !GENERIC_SUBTERMS.contains(tail)) {
            sink.accept(tail, group, primary, false);
        }
    }
}
