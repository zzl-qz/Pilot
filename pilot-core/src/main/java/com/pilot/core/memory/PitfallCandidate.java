package com.pilot.core.memory;

import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.Comparator;

/**
 * 单次运行蒸馏出的规则候选条目（仅展示与待确认，绝不自动写入用户规则文件）
 */
@Getter
@EqualsAndHashCode
public class PitfallCandidate {

    public static final int MAX_TRIGGER_CHARS = 100; // 触发条件摘要最大字符数
    public static final int MAX_RULE_CHARS = 140; // 建议规则文本最大字符数

    public static final Comparator<PitfallCandidate> DETERMINISTIC_ORDER =
            Comparator.comparingInt(PitfallCandidate::evidenceCount).reversed()
                    .thenComparingInt(candidate -> candidate.category().ordinal())
                    .thenComparing(PitfallCandidate::triggerCondition)
                    .thenComparing(PitfallCandidate::suggestedRule);

    private final Category category; // 候选来源类别
    private final String triggerCondition; // 触发条件摘要（已脱敏且截断）
    private final String suggestedRule; // 建议沉淀的极短规则文本（已脱敏且截断）
    private final int evidenceCount; // 本次运行中去重合并后的命中证据次数

    /**
     * 规则候选来源类别
     */
    public enum Category {
        FAILURE_RECOVERY("failure_recovery"),
        USER_STEERING("user_steering"),
        ENV_CONSTRAINT("env_constraint");

        private final String wireName; // 稳定序列化标识

        Category(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    // 构造规则候选：触发条件和建议规则都在入队前立刻脱敏并压成单行，防止密钥漏进草稿
    public PitfallCandidate(Category category, String triggerCondition, String suggestedRule, int evidenceCount) {
        this.category = Checks.isNotNull(category, "候选类别 category 不能为空");
        this.triggerCondition = sanitizeField(triggerCondition, MAX_TRIGGER_CHARS);
        this.suggestedRule = sanitizeField(suggestedRule, MAX_RULE_CHARS);
        this.evidenceCount = Math.max(1, evidenceCount);
    }

    /**
     * 渲染为待用户确认后可写入 .pilot/rules 的极短 Markdown 规则行（纯函数，不执行写盘）
     */
    public String formatRuleBullet() {
        return "- [" + category.wireName() + "] 当 " + triggerCondition + " 时：" + suggestedRule + "（证据 x"
                + evidenceCount + "）";
    }

    /**
     * 渲染为待用户确认后可沉淀进 MEMORY.md 的紧凑条目行（纯函数，不执行写盘）
     */
    public String formatMemoryLine() {
        return "- [pitfall/" + category.wireName() + "] " + triggerCondition + " -> " + suggestedRule;
    }

    /**
     * 返回累加证据计数后的新候选对象
     */
    public PitfallCandidate withAddedEvidence(int additionalCount) {
        int nextCount = Math.max(1, evidenceCount + Math.max(0, additionalCount));
        return new PitfallCandidate(category, triggerCondition, suggestedRule, nextCount);
    }

    public Category category() {
        return category;
    }

    public String triggerCondition() {
        return triggerCondition;
    }

    public String suggestedRule() {
        return suggestedRule;
    }

    public int evidenceCount() {
        return evidenceCount;
    }

    // 先过密钥脱敏器再压成单行截断
    private static String sanitizeField(String rawText, int maxChars) {
        if (rawText == null || rawText.isBlank()) {
            return "";
        }
        return Texts.oneLine(SecretScrubber.scrub(rawText), maxChars);
    }
}
