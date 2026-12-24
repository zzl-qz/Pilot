package com.pilot.core.lint;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 仓库未配置自有 lint 时的内置浅检查：仅检查本次新增行中的裸数字与重复字符串，
 * 不理解业务语义，也不做跨文件克隆扫描
 */
final class BuiltinLint {

    private static final Set<String> ALLOWED_NUMBERS = Set.of("0", "1", "-1", "2", "10", "100"); // 允许直接出现的常见基数
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w.])-?\\d+(?:\\.\\d+)?(?![\\w.])"); // 独立数值字面量
    private static final Pattern STRING = Pattern.compile("\"[^\"\\\\]{5,80}\"|'[^'\\\\]{5,80}'"); // 5~80 字符的字面量串
    private static final int REPEAT_LIMIT = 3; // 同字符串在文件内重复出现阈值
    private static final int MAX_FINDINGS = 8; // 单文件最多返回的浅检查条数

    private BuiltinLint() {
    }

    /**
     * 扫描本次新增代码中的裸数字与高频重复字符串，返回最多 8 条简明提示
     */
    static List<String> scan(String path, String before, String after) {
        List<String> added = addedLines(before, after);
        if (added.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();

        // 1. 扫描本次新增行里的业务裸数字（先线性脱敏字符串字面量，避免长串引发回溯）
        for (String line : added) {
            if (isComment(line)) {
                continue;
            }
            String code = ReuseTextSupport.maskStringLiterals(line);
            Matcher numbers = NUMBER.matcher(code);
            if (!numbers.find() || ALLOWED_NUMBERS.contains(numbers.group())) continue;
            out.add(path + ": 裸数字 " + numbers.group() + "。业务阈值建议写成有名字的常量；一次性的值可以保留");
            if (out.size() >= MAX_FINDINGS) return List.copyOf(out);
        }

        // 2. 统计整份文件内重复出现达到阈值且本次新增行涉及的字符串字面量
        Map<String, Integer> counts = new LinkedHashMap<>();
        Matcher strings = STRING.matcher(after == null ? "" : after);
        while (strings.find()) {
            counts.merge(strings.group(), 1, Integer::sum);
        }
        String addedBlock = String.join("\n", added);
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() < REPEAT_LIMIT || !addedBlock.contains(entry.getKey())) {
                continue;
            }
            out.add(path + ": 字符串 " + entry.getKey() + " 出现 " + entry.getValue() + " 次。同一概念建议提成常量");
            if (out.size() >= MAX_FINDINGS) {
                break;
            }
        }
        return List.copyOf(out);
    }

    /** 提取本次改写中相对原文新增的非空行文本（按出现次数做多重集差集） */
    static List<String> addedLines(String before, String after) {
        List<String> added = new ArrayList<>();
        diffAdded(before, after, key -> !key.isEmpty(), (number, key) -> added.add(key));
        return added;
    }

    /** 提取本次改写中相对原文新增的非空行 1-based 行号集合 */
    static Set<Integer> addedLineNumbers(String before, String after) {
        Set<Integer> numbers = new LinkedHashSet<>();
        diffAdded(before, after, key -> !key.isEmpty(), (number, key) -> numbers.add(number));
        return numbers;
    }

    /**
     * 按多重集差集遍历本次新增行（1-based 行号与去首尾空白文本），过滤条件由调用方决定
     */
    static void diffAdded(String before, String after, Predicate<String> include, BiConsumer<Integer, String> onAdded) {
        // 1. 先统计改动前每行文本出现的次数，作为后续抵消旧行的基数表
        Map<String, Integer> existing = new LinkedHashMap<>();
        for (String line : lines(before)) {
            String key = line.strip();
            if (include.test(key)) {
                existing.merge(key, 1, Integer::sum);
            }
        }

        // 2. 顺序扫描改动后的每一行：基数表还有余量就扣减一次，扣光之后的就是本次新增行
        int number = 0;
        for (String line : lines(after)) {
            number++;
            String key = line.strip();
            if (!include.test(key)) {
                continue;
            }
            int left = existing.getOrDefault(key, 0);
            if (left > 0) {
                existing.put(key, left - 1);
            } else {
                onAdded.accept(number, key);
            }
        }
    }

    /** 粗筛常见单行或块注释行，避免把注释里的版本号/日期当成业务裸数字误报 */
    private static boolean isComment(String line) {
        String trimmed = line.strip();
        return trimmed.startsWith("//") || trimmed.startsWith("#") || trimmed.startsWith("*")
                || trimmed.startsWith("/*");
    }

    /** 按跨平台换行符（\r\n / \n / \r）把文本切分成行列表 */
    static List<String> lines(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        return List.of(text.split("\\R"));
    }
}
