package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.pilot.core.message.ToolCall;

import lombok.Getter;

/**
 * 元数据捕获过程的可变聚合状态与通用有界集合/文本规范化辅助
 */
@Getter
class ContextPinsState {

    static final int MAX_EVIDENCE_REFS = 24; // 归档证据引用滑动上限
    static final int MAX_USER_CONSTRAINTS = 8; // 用户硬约束条目上限
    static final int MAX_MODIFIED_FILES = 40; // 已改文件清单条目上限
    static final int MAX_VERIFICATION_CHECKS = 6; // 验证检查条目上限
    static final int MAX_PENDING_COMMANDS = 8; // 活跃后台命令条目上限
    static final int MAX_ENVIRONMENT_CONSTRAINTS = 8; // 运行环境约束上限
    static final int MAX_DEAD_ENDS = 8; // 失败死路黑名单上限
    static final int MAX_ACTIVE_SKILLS = 16; // 激活技能条目上限
    static final int MAX_COMMAND_CHARS = 120; // 命令展示最大长度
    private static final int COMMAND_HEAD_CHARS = 74; // 长命令保留头部字符数
    private static final int COMMAND_TAIL_CHARS = 42; // 长命令保留尾部字符数

    private final List<String> requests = new ArrayList<>(); // 用户原始请求序列
    private final LinkedHashSet<String> references = new LinkedHashSet<>(); // 归档工具输出定位引用
    private final LinkedHashMap<String, String> userConstraints = new LinkedHashMap<>(); // 用户硬约束（规范键 -> 原文）
    private final LinkedHashSet<String> modifiedFiles = new LinkedHashSet<>(); // 已修改文件清单
    private final LinkedHashMap<String, String> verificationChecks = new LinkedHashMap<>(); // 验证检查记录（命令键 -> 结论）
    private final LinkedHashSet<String> envConstraints = new LinkedHashSet<>(); // 嵌套沙箱等环境限制
    private final LinkedHashMap<String, String> deadEnds = new LinkedHashMap<>(); // 已证实不可行路径/命令黑名单
    private final LinkedHashSet<String> skills = new LinkedHashSet<>(); // 已激活技能名称
    private final LinkedHashMap<String, String> pendingCommands = new LinkedHashMap<>(); // 尚未结束的后台命令
    private final LinkedHashSet<String> truncatedFields = new LinkedHashSet<>(); // 曾因上限截断的字段名
    private final Map<String, ToolCall> callsById = new HashMap<>(); // callId -> 工具调用记录
    private final Map<String, Integer> repeatFailureCounts = new HashMap<>(); // 同目标连续失败计数

    // 固定上限集合：装满后丢弃新来的，适合保留最早激活的技能和环境限制
    static void addBoundedSet(String value, LinkedHashSet<String> target, int maxSize) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (target.size() >= maxSize && !target.contains(value)) {
            return;
        }
        target.add(value);
    }

    // 滑动窗口集合：重复元素移到队尾刷新新鲜度，满载时挤掉最老的一条
    static void addSlidingSet(LinkedHashSet<String> target, String value, int maxSize) {
        if (value == null || value.isBlank()) {
            return;
        }

        // 先删再加确保顺序更新到最新，超容量时从头部逐个踢掉最旧记录
        target.remove(value);
        while (target.size() >= maxSize) {
            Iterator<String> iterator = target.iterator();
            if (!iterator.hasNext()) {
                break;
            }
            iterator.next();
            iterator.remove();
        }
        target.add(value);
    }

    // 滑动窗口 Map：同 key 覆盖并移到队尾，满载时淘汰最久没更新的键
    static void putBoundedMap(LinkedHashMap<String, String> target, String key, String value, int maxSize) {
        if (key == null || key.isEmpty() || value == null || value.isBlank()) {
            return;
        }

        // 先移除旧槽位，腾出容量后再写到末尾，保持按更新时间排序
        target.remove(key);
        while (target.size() >= maxSize) {
            Iterator<String> iterator = target.keySet().iterator();
            if (!iterator.hasNext()) {
                break;
            }
            iterator.next();
            iterator.remove();
        }
        target.put(key, value);
    }

    /**
     * 首尾保留裁剪长命令（保留开头可执行名与末尾 test/verify 目标 token），防止截断破坏语义与去重
     */
    static String summarizeCommand(String raw, int maxChars) {
        String single = singleLine(raw);
        if (single.length() <= maxChars) {
            return single;
        }

        // 按 6:4 比例切头尾（默认长度走固定常量），头部截断点避开双字代理对
        int headLen = maxChars == MAX_COMMAND_CHARS ? COMMAND_HEAD_CHARS : maxChars * 6 / 10;
        int tailLen = maxChars == MAX_COMMAND_CHARS ? COMMAND_TAIL_CHARS : Math.max(12, maxChars - headLen - 3);
        int headEnd = Math.min(single.length(), headLen);
        if (headEnd > 0 && Character.isHighSurrogate(single.charAt(headEnd - 1))) {
            headEnd--;
        }
        String head = single.substring(0, headEnd).stripTrailing();

        // 尾部尽量对齐到空格后的完整参数起始位置，避免把参数名劈成半截
        int tailStart = Math.max(head.length(), single.length() - tailLen);
        int space = single.indexOf(' ', tailStart);
        int cutTail = space > 0 && space + 1 < single.length() ? space + 1 : tailStart;
        if (cutTail < single.length() && Character.isLowSurrogate(single.charAt(cutTail))) {
            cutTail++;
        }
        String tail = single.substring(cutTail).stripLeading();
        return head + " … " + tail;
    }

    // 合并连续空白为单个空格并去首尾空格
    static String singleLine(String raw) {
        return raw == null ? "" : raw.replaceAll("\\s+", " ").strip();
    }

    // 统一反斜杠和 "./" 前缀，让 "./foo/bar" 和 "foo\bar" 落到同一个死路键上方便自愈
    static String normalizeDeadEndTarget(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }

        // 先压成单行并统一斜杠，再逐段剥掉每个参数开头的相对路径 "./"
        String single = singleLine(raw).replace('\\', '/');
        String[] parts = single.split(" ");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            while (part.startsWith("./")) {
                part = part.substring(2);
            }
            parts[i] = part;
        }
        return String.join(" ", parts);
    }

    // 生成大小写无关的规范化去重键
    static String normalizeKey(String raw) {
        return normalizeDeadEndTarget(raw).toLowerCase(Locale.ROOT);
    }
}
