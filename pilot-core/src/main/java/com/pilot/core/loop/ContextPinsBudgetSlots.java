package com.pilot.core.loop;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import com.pilot.kit.wire.Jsons;

import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 元数据预算槽位与序列化渲染器：负责解析/序列化 pilot_context_metadata JSON、
 * 按字段优先级降级裁剪以及保护闭合元数据标签不被极端截断破坏
 */
@Getter
class ContextPinsBudgetSlots {

    private static final ObjectMapper JSON = Jsons.mapper();
    private static final String TRUNCATED_GOAL_MARK = "\n…（超长目标已截断）\n";
    private static final String SHAVED_SUMMARY_MARK = "\n[中间已截断以留出上下文]\n";
    private static final int GOAL_HEAD_PERCENT = 65; // 目标字段内截断保留头部占比，兼顾任务名与验收条件

    private final int schemaVersion; // 元数据结构版本号
    private final String source; // 源消息 SHA-256 指纹
    private final int coveredMessages; // 覆盖消息条数
    private final List<String> requests = new ArrayList<>(); // 用户请求槽位
    private final List<String> references = new ArrayList<>(); // 归档引用槽位
    private final List<String> userConstraints = new ArrayList<>(); // 用户约束槽位
    private final List<String> modifiedFiles = new ArrayList<>(); // 已改文件槽位
    private final List<String> verificationChecks = new ArrayList<>(); // 验证记录槽位
    private final List<String> envConstraints = new ArrayList<>(); // 环境限制槽位
    private final List<String> deadEnds = new ArrayList<>(); // 死路黑名单槽位
    private final List<String> skills = new ArrayList<>(); // 激活技能槽位
    private final LinkedHashMap<String, String> pendingCommands = new LinkedHashMap<>(); // 活跃后台命令槽位
    private final LinkedHashSet<String> truncatedFields = new LinkedHashSet<>(); // 已截断字段集合

    ContextPinsBudgetSlots(int schemaVersion, String source, int coveredMessages) {
        this.schemaVersion = schemaVersion;
        this.source = source;
        this.coveredMessages = coveredMessages;
    }

    // 从采集完的 ContextPinsState 拷贝各槽位并套用初始条数上限
    static ContextPinsBudgetSlots fromState(ContextPinsState state, String source, int coveredMessages) {
        // 先原样搬进所有槽位，最后统一走 applyCaptureLimits 做超限裁剪并记录 truncatedFields
        ContextPinsBudgetSlots slots = new ContextPinsBudgetSlots(1, source == null ? "" : source, coveredMessages);
        slots.requests.addAll(state.getRequests());
        slots.references.addAll(state.getReferences());
        slots.userConstraints.addAll(state.getUserConstraints().values());
        slots.modifiedFiles.addAll(state.getModifiedFiles());
        slots.verificationChecks.addAll(state.getVerificationChecks().values());
        slots.pendingCommands.putAll(state.getPendingCommands());
        slots.envConstraints.addAll(state.getEnvConstraints());
        slots.deadEnds.addAll(state.getDeadEnds().values());
        slots.skills.addAll(state.getSkills());
        slots.truncatedFields.addAll(state.getTruncatedFields());
        slots.applyCaptureLimits();
        return slots;
    }

    // 把已解析的 JSON 元数据反序列化回槽位对象，方便做预算降级重排
    static ContextPinsBudgetSlots fromJson(JsonNode metadata) {
        ContextPinsBudgetSlots slots = new ContextPinsBudgetSlots(metadata.path("schema_version").asInt(1),
            metadata.path("source_sha256").asString(""), metadata.path("covered_messages").asInt(0));
        ContextPinsExtractor.inheritStatus(metadata, slots.truncatedFields, slots.pendingCommands);
        copyArray(metadata.path("evidence_refs"), slots.references);
        copyArray(metadata.path("user_requests"), slots.requests);
        copyArray(metadata.path("user_constraints"), slots.userConstraints);
        copyArray(metadata.path("modified_files"), slots.modifiedFiles);
        copyArray(metadata.path("verification_state").path("checks"), slots.verificationChecks);
        copyArray(metadata.path("environment_constraints"), slots.envConstraints);
        copyArray(metadata.path("dead_ends"), slots.deadEnds);
        copyArray(metadata.path("active_skills"), slots.skills);
        return slots;
    }

    /** 仅解析最外层闭合元数据块中的 JSON */
    static JsonNode parsedMetadata(String text) {
        int start = text.lastIndexOf(ContextPins.MARKER);
        int endTag = start < 0 ? -1 : text.lastIndexOf(ContextPins.END);
        if (start < 0 || endTag <= start) {
            return null;
        }
        try {
            JsonNode metadata = JSON.readTree(text.substring(start + ContextPins.MARKER.length(), endTag));
            return metadata.path("user_requests").isArray() && metadata.path("evidence_refs").isArray() ? metadata
                : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** 极端超窗裁剪保护：包含闭合元数据块时只裁正文并按需压缩元数据，绝不切破 JSON 标签 */
    static String shaveHandoff(String content, int maxChars) {
        if (content == null || maxChars <= 0) {
            return null;
        }

        // 先定位最外层闭合元数据块；找不到说明不是交接消息，返回 null 让上层走普通裁剪
        int start = content.lastIndexOf(ContextPins.MARKER);
        int endTag = start < 0 ? -1 : content.lastIndexOf(ContextPins.END);
        if (start < 0 || endTag <= start) {
            return null;
        }
        if (content.length() <= maxChars) {
            return content;
        }

        // 把正文和元数据块拆开各自算预算：元数据优先给足 2/3，剩下的空间再拿去截正文
        String prefix = content.substring(0, start);
        String suffix = endTag + ContextPins.END.length() < content.length()
            ? content.substring(endTag + ContextPins.END.length()) : "";
        String body = suffix.isEmpty() ? prefix : prefix + suffix;
        String pins = content.substring(start, endTag + ContextPins.END.length());
        int pinBudget =
            maxChars < 400 ? Math.max(0, maxChars - 80) : Math.min(pins.length(), Math.max(256, maxChars * 2 / 3));
        String keptPins = pins.length() <= pinBudget ? pins : limit(pins, pinBudget);
        int bodyBudget = Math.max(0, maxChars - keptPins.length());
        String trimmedBody = trimHandoffPrefix(body, bodyBudget);
        String combined = trimmedBody + keptPins;
        if (combined.length() > maxChars) {
            keptPins = limit(pins, Math.max(0, maxChars - trimmedBody.length()));
            combined = trimmedBody + keptPins;
        }
        return combined.length() <= maxChars ? combined : "";
    }

    /** 按字段优先级降级以严守长度上限，保证 JSON 合法闭合且首尾用户目标共享预算 */
    static String limit(String pins, int max) {
        if (pins == null || max <= 0) {
            return "";
        }
        JsonNode metadata = parsedMetadata(pins);
        if (metadata == null) {
            return emptyMetadata(max);
        }
        if (pins.startsWith(ContextPins.MARKER) && pins.endsWith(ContextPins.END) && pins.length() <= max) {
            return pins;
        }

        ContextPinsBudgetSlots slots = fromJson(metadata);
        String fitted = slots.rendered();
        if (fitted.length() <= max) {
            return fitted;
        }
        while (slots.requests.size() > 2 && fitted.length() > max) {
            slots.truncatedFields.add("user_requests");
            slots.requests.remove(1);
            fitted = slots.rendered();
        }
        if (fitted.length() <= max) {
            return fitted;
        }

        // 先为首尾两轮预留摘录空间，其余低优先级槽位依次淘汰后再把剩余预算还给两轮原文
        List<String> originals = List.copyOf(slots.requests);
        int reserve = Math.max(32, max / 4 / Math.max(1, originals.size()));
        if (originals.stream().anyMatch(request -> request.length() > reserve + TRUNCATED_GOAL_MARK.length())) {
            slots.truncatedFields.add("user_requests");
            slots.requests.replaceAll(request -> excerpt(request, reserve));
            fitted = slots.rendered();
        }
        while (fitted.length() > max && slots.evictNextLowestPriorityField()) {
            fitted = slots.rendered();
        }
        if (fitted.length() <= max && originals.equals(slots.requests)) {
            return fitted;
        }
        slots.truncatedFields.add("user_requests");
        String result = slots.fitRequests(originals, max);
        if (!result.isEmpty()) {
            return result;
        }
        // 极小预算下宁可只保留用户原文，也不让溢出提示把目标全部挤掉
        slots.truncatedFields.clear();
        result = slots.fitRequests(originals, max);
        if (result.isEmpty() && originals.size() == 2) {
            result = slots.fitRequests(List.of(originals.getFirst()), max);
        }
        return result.isEmpty() ? emptyMetadata(max) : result;
    }

    String rendered() {
        return renderedWithRequests(requests);
    }

    // 对刚采集完的各槽位套用默认条数上限，被裁掉的字段一律记入 truncatedFields
    private void applyCaptureLimits() {
        trimUserConstraints();
        if (modifiedFiles.size() > ContextPinsState.MAX_MODIFIED_FILES) {
            truncatedFields.add("modified_files");
            modifiedFiles.subList(0, modifiedFiles.size() - ContextPinsState.MAX_MODIFIED_FILES).clear();
        }
        trimPendingCommands();
        while (verificationChecks.size() > ContextPinsState.MAX_VERIFICATION_CHECKS) {
            evictVerification();
        }
    }

    // 超出用户约束条数上限时按优先级逐条淘汰（优先保禁止项和头尾纠偏）
    private void trimUserConstraints() {
        if (userConstraints.size() <= ContextPinsState.MAX_USER_CONSTRAINTS) return;
        truncatedFields.add("user_constraints");
        while (userConstraints.size() > ContextPinsState.MAX_USER_CONSTRAINTS) {
            ContextPinsExtractor.evictConstraint(userConstraints);
        }
    }

    // 后台命令超上限时从最老的条目开始淘汰
    private void trimPendingCommands() {
        if (pendingCommands.size() <= ContextPinsState.MAX_PENDING_COMMANDS) return;
        truncatedFields.add("pending_commands");
        while (pendingCommands.size() > ContextPinsState.MAX_PENDING_COMMANDS) {
            pendingCommands.pollFirstEntry();
        }
    }

    // 按价值从低到高每次淘汰一条元数据（归档引用 -> 技能 -> 死路 -> 环境限制 -> 已改文件 -> 验证 -> 后台命令 -> 用户约束）
    private boolean evictNextLowestPriorityField() {
        // 先丢最容易重新查到的辅助引用和技能，最关键的用户硬约束放到最后才动
        if (!references.isEmpty()) {
            references.removeFirst();
        } else if (!skills.isEmpty()) {
            skills.removeFirst();
        } else if (!deadEnds.isEmpty()) {
            deadEnds.removeFirst();
        } else if (!envConstraints.isEmpty()) {
            envConstraints.removeFirst();
        } else if (!modifiedFiles.isEmpty()) {
            truncatedFields.add("modified_files");
            modifiedFiles.removeFirst();
        } else if (!verificationChecks.isEmpty()) {
            evictVerification();
        } else if (!pendingCommands.isEmpty()) {
            truncatedFields.add("pending_commands");
            pendingCommands.pollFirstEntry();
        } else if (!userConstraints.isEmpty()) {
            truncatedFields.add("user_constraints");
            ContextPinsExtractor.evictConstraint(userConstraints);
        } else {
            return false;
        }
        return true;
    }

    // 二分查找每条用户诉求最多能留多少字符，把淘汰完低优字段后空出来的预算全还给用户原文
    private String fitRequests(List<String> originals, int max) {
        int low = 1;
        int high = Math.min(max, originals.stream().mapToInt(String::length).max().orElse(0));
        String best = "";

        // 用无符号右移求中点防溢出，每次用完整 JSON 序列化后的真实长度去比对 max（把转义膨胀算进去）
        while (low <= high) {
            int keep = (low + high) >>> 1;
            List<String> excerpts = originals.stream().map(request -> excerpt(request, keep)).toList();
            String candidate = renderedWithRequests(excerpts);
            if (candidate.length() <= max) {
                best = candidate;
                low = keep + 1;
            } else {
                high = keep - 1;
            }
        }
        return best;
    }

    // 淘汰验证记录时先丢已过期和已通过的，真动到实时 FAIL 时额外标明 failures 已截断防误判“全绿”
    private void evictVerification() {
        truncatedFields.add("verification_state.checks");
        for (String prefix : List.of("STALE_PASS ", "STALE_INCOMPLETE ", "STALE_FAIL ", "PASS ", "INCOMPLETE ")) {
            if (removeFirstCheckWithPrefix(prefix)) return;
        }
        verificationChecks.removeFirst();
        truncatedFields.add("verification_state.failures");
    }

    // 删除第一条带指定状态前缀的验证记录
    private boolean removeFirstCheckWithPrefix(String prefix) {
        for (int i = 0; i < verificationChecks.size(); i++) {
            if (!verificationChecks.get(i).startsWith(prefix)) continue;
            verificationChecks.remove(i);
            return true;
        }
        return false;
    }

    // 把当前槽位序列化成带闭合 XML 标签的 JSON 元数据块，空字段省略以省空间
    private String renderedWithRequests(List<String> reqs) {
        // 先写固定头字段和必填数组，再按需追加非空可选槽位
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("schema_version", schemaVersion);
        payload.put("source_sha256", source);
        payload.put("covered_messages", coveredMessages);
        payload.put("user_requests", reqs);
        payload.put("evidence_refs", references);
        if (!userConstraints.isEmpty()) payload.put("user_constraints", userConstraints);
        if (!modifiedFiles.isEmpty()) payload.put("modified_files", modifiedFiles);
        putVerificationState(payload);
        if (!pendingCommands.isEmpty()) payload.put("pending_commands", pendingCommands);
        if (!envConstraints.isEmpty()) payload.put("environment_constraints", envConstraints);
        if (!deadEnds.isEmpty()) payload.put("dead_ends", deadEnds);
        if (!skills.isEmpty()) payload.put("active_skills", skills);

        // 用户诉求或硬约束被裁过时，顺手挂上 read_task_history 提示模型可以回去翻完整原文
        if (!truncatedFields.isEmpty()) payload.put("truncated_fields", truncatedFields);
        if (truncatedFields.contains("user_requests") || truncatedFields.contains("user_constraints")) {
            payload.put("user_history_tool", "read_task_history");
        }
        return ContextPins.MARKER + JSON.writeValueAsString(payload) + ContextPins.END;
    }

    // 写入验证状态摘要；如果之前被迫丢掉过失败记录，绝不能继续对外标成 verified
    private void putVerificationState(Map<String, Object> payload) {
        if (verificationChecks.isEmpty()) return;
        String status = ContextPinsToolTracker.verificationStatus(verificationChecks);
        if ("verified".equals(status) && truncatedFields.contains("verification_state.failures")) status = "incomplete";
        Map<String, Object> verification = new LinkedHashMap<>();
        verification.put("status", status);
        verification.put("checks", verificationChecks);
        payload.put("verification_state", verification);
    }

    // 把 JSON 数组里的文本元素顺次拷贝到目标列表
    private static void copyArray(JsonNode node, List<String> target) {
        if (node.isArray()) {
            node.forEach(item -> target.add(item.asString("")));
        }
    }

    /** 首 65% + 截断标记 + 尾 35%：任务名和结尾验收条件都尽量保留，且避免切破代理对 */
    private static String excerpt(String goal, int keep) {
        if (keep + TRUNCATED_GOAL_MARK.length() >= goal.length()) {
            return goal;
        }
        int head = keep * GOAL_HEAD_PERCENT / 100;
        int tailStart = goal.length() - (keep - head);
        if (head > 0 && Character.isHighSurrogate(goal.charAt(head - 1))) {
            head--;
        }
        if (tailStart < goal.length() && Character.isLowSurrogate(goal.charAt(tailStart))) {
            tailStart++;
        }
        return goal.substring(0, head) + TRUNCATED_GOAL_MARK + goal.substring(tailStart);
    }

    /** 截断交接摘要正文时保留首行交接标记与尾段关键信息 */
    private static String trimHandoffPrefix(String prefix, int budget) {
        if (budget <= 0 || prefix.isEmpty()) {
            return "";
        }
        if (prefix.length() <= budget) {
            return prefix;
        }

        // 预算紧到塞不下省略标记+最小头尾时，退化成纯前缀截断（避开切碎 UTF-16 代理对）
        int markLen = SHAVED_SUMMARY_MARK.length();
        if (budget <= markLen + 40) {
            int cut = budget;
            if (cut > 0 && Character.isHighSurrogate(prefix.charAt(cut - 1))) {
                cut--;
            }
            return prefix.substring(0, cut);
        }

        // 常规情况按 2/3 头 + 1/3 尾保留，首尾边界都避开表情符号等双字代理对
        int keep = budget - markLen;
        int head = Math.max(40, keep * 2 / 3);
        int tail = Math.max(0, keep - head);
        if (head > 0 && Character.isHighSurrogate(prefix.charAt(head - 1))) {
            head--;
        }
        int tailStart = prefix.length() - tail;
        if (tailStart < prefix.length() && Character.isLowSurrogate(prefix.charAt(tailStart))) {
            tailStart++;
        }
        return prefix.substring(0, head) + SHAVED_SUMMARY_MARK + prefix.substring(tailStart);
    }

    /** 上限小到连空壳都放不下时返回空串，绝不产出缺闭合标签的残片 */
    private static String emptyMetadata(int max) {
        String shell = ContextPins.MARKER + JSON.writeValueAsString(Map.of("schema_version", 1, "source_sha256", "",
            "covered_messages", 0, "user_requests", List.of(), "evidence_refs", List.of())) + ContextPins.END;
        return shell.length() <= max ? shell : "";
    }
}
