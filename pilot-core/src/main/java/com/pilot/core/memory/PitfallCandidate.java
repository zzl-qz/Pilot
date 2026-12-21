// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.core.memory;

import java.util.Comparator;
import java.util.Objects;

import com.pilot.core.util.SecretScrubber;
import com.pilot.core.util.Texts;

/**
 * 单次运行蒸馏出的规则候选条目（仅展示与待确认，绝不自动写入用户规则文件）。
 *
 * @param category         候选来源类别
 * @param triggerCondition 触发条件摘要（已脱敏且截断）
 * @param suggestedRule    建议沉淀的极短规则文本（已脱敏且截断）
 * @param evidenceCount    本次运行中去重合并后的命中证据次数
 */
public record PitfallCandidate(Category category, String triggerCondition, String suggestedRule, int evidenceCount) {

    public static final int MAX_TRIGGER_CHARS = 100;
    public static final int MAX_RULE_CHARS = 140;

    public static final Comparator<PitfallCandidate> DETERMINISTIC_ORDER =
        Comparator.comparingInt(PitfallCandidate::evidenceCount).reversed()
            .thenComparingInt(candidate -> candidate.category().ordinal())
            .thenComparing(PitfallCandidate::triggerCondition).thenComparing(PitfallCandidate::suggestedRule);

    /** 规则候选来源类别。 */
    public enum Category {
        FAILURE_RECOVERY("failure_recovery"), USER_STEERING("user_steering"), ENV_CONSTRAINT("env_constraint");

        private final String wireName;

        Category(String wireName) {
            this.wireName = wireName;
        }

        /**
         * 返回类别的稳定序列化标识。
         *
         * <p>示例：{@code String label = PitfallCandidate.Category.ENV_CONSTRAINT.wireName();}
         */
        public String wireName() {
            return wireName;
        }
    }

    public PitfallCandidate {
        category = Objects.requireNonNull(category, "category must not be null");
        triggerCondition = sanitizeField(triggerCondition, MAX_TRIGGER_CHARS);
        suggestedRule = sanitizeField(suggestedRule, MAX_RULE_CHARS);
        evidenceCount = Math.max(1, evidenceCount);
    }

    /**
     * 渲染为待用户确认后可写入 {@code .pilot/rules} 的极短 Markdown 规则行（纯函数，不执行写盘）。
     *
     * <p>示例：{@code String line = candidate.formatRuleBullet();}
     */
    public String formatRuleBullet() {
        return "- [" + category.wireName() + "] 当 " + triggerCondition + " 时：" + suggestedRule + "（证据 x" + evidenceCount
            + "）";
    }

    /**
     * 渲染为待用户确认后可沉淀进 {@code MEMORY.md} 的紧凑条目行（纯函数，不执行写盘）。
     *
     * <p>示例：{@code String entry = candidate.formatMemoryLine();}
     */
    public String formatMemoryLine() {
        return "- [pitfall/" + category.wireName() + "] " + triggerCondition + " -> " + suggestedRule;
    }

    /**
     * 返回累加证据计数后的新候选对象。
     *
     * <p>示例：{@code PitfallCandidate merged = candidate.withAddedEvidence(1);}
     */
    public PitfallCandidate withAddedEvidence(int additionalCount) {
        int nextCount = Math.max(1, evidenceCount + Math.max(0, additionalCount));
        return new PitfallCandidate(category, triggerCondition, suggestedRule, nextCount);
    }

    private static String sanitizeField(String rawText, int maxChars) {
        if (rawText == null || rawText.isBlank()) {
            return "";
        }
        return Texts.oneLine(SecretScrubber.scrub(rawText), maxChars);
    }
}
