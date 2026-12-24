package com.pilot.core.contract;

import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 插件与核心之间的版本化契约表：新增字段/可选能力不升大版本，删除或改语义必须升大版本
 */
public final class Contracts {

    /**
     * 已发布的单个核心契约（引用格式为 id@major）
     */
    @Getter
    @EqualsAndHashCode
    public static class Contract {
        private final String id; // 契约标识（不含版本号）
        private final int major; // 契约主版本号
        private final String since; // 引入该契约的核心版本
        private final String summary; // 契约能力摘要说明

        public Contract(String id, int major, String since, String summary) {
            this.id = id;
            this.major = major;
            this.since = since;
            this.summary = summary;
        }

        public String reference() {
            return id + "@" + major;
        }

        public String id() {
            return id;
        }

        public int major() {
            return major;
        }

        public String since() {
            return since;
        }

        public String summary() {
            return summary;
        }
    }

    /**
     * 契约声明校验结果（satisfied 为真时 missing 与 unknown 均为空）
     */
    @Getter
    @EqualsAndHashCode
    public static class Check {
        private final boolean satisfied; // 声明的契约是否全部满足
        private final List<String> missing; // 版本不匹配的契约引用列表
        private final List<String> unknown; // 未知标识或格式非法的契约声明列表

        public Check(boolean satisfied, List<String> missing, List<String> unknown) {
            this.satisfied = satisfied;
            this.missing = Copies.list(missing);
            this.unknown = Copies.list(unknown);
        }

        public static Check ok() {
            return new Check(true, List.of(), List.of());
        }

        public boolean satisfied() {
            return satisfied;
        }

        public List<String> missing() {
            return missing;
        }

        public List<String> unknown() {
            return unknown;
        }

        /**
         * 生成面向用户的可读不兼容提示文案
         */
        public String describe() {
            if (satisfied) {
                return "";
            }
            if (!unknown.isEmpty()) {
                return "声明了核心不认识的契约：" + String.join("、", unknown);
            }
            return "核心当前不提供：" + String.join("、", missing);
        }
    }

    private static final Map<String, Contract> PUBLISHED = published();

    private Contracts() {
    }

    /**
     * 登记当前核心对外承诺的全部稳定能力清单，用 TreeMap 保证遍历和展示顺序稳定
     */
    private static Map<String, Contract> published() {
        Map<String, Contract> map = new TreeMap<>();
        // 统一维护工具、钩子、事件与扩展协议的主版本号，破坏兼容时这里必须升 major
        for (Contract contract : List.of(
                new Contract("tool.read_file", 1, "1.0", "读取工作区文件，返回文本或图片"),
                new Contract("tool.list_dir", 1, "1.0", "列目录"),
                new Contract("tool.glob_files", 1, "1.0", "按路径模式找文件"),
                new Contract("tool.search_text", 1, "1.0", "按内容搜索文件"),
                new Contract("tool.edit_file", 1, "1.0", "按唯一匹配替换文件片段"),
                new Contract("tool.create_file", 1, "1.0", "创建文件"),
                new Contract("tool.apply_patch", 1, "1.0", "应用跨文件补丁"),
                new Contract("tool.run_command", 1, "1.0", "执行命令并返回退出码与输出"),
                new Contract("tool.update_plan", 1, "1.0", "维护执行计划"),
                new Contract("hook.pre_tool_use", 1, "1.0", "工具执行前的确定性钩子"),
                new Contract("hook.post_tool_use", 1, "1.0", "工具执行后的确定性钩子"),
                new Contract("event.run_end", 1, "1.0", "一次运行结束事件"),
                new Contract("event.tool_result", 1, "1.0", "工具结果事件"),
                new Contract("skill.frontmatter", 1, "1.0", "SKILL.md 的 frontmatter 字段与语义"),
                new Contract("ext.plugin_host", 1, "1.0", "跨进程 stdio JSON-RPC 2.0 扩展插件协议"))) {
            map.put(contract.getId(), contract);
        }
        return Map.copyOf(map);
    }

    /**
     * 返回核心当前发布的全部契约（按 id 字典序排列）
     */
    public static List<Contract> publishedContracts() {
        return List.copyOf(PUBLISHED.values());
    }

    public static Optional<Contract> find(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(PUBLISHED.get(id.strip()));
    }

    /**
     * 校验插件声明的一组契约是否都被当前核心支持；格式写错或版本对不上就汇总报错，不放行半残插件
     */
    public static Check check(List<String> declared) {
        if (declared == null || declared.isEmpty()) {
            return Check.ok();
        }

        // 逐条拆出 id@major，分别归类「不认识/格式坏掉」和「主版本对不上」
        List<String> missing = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String raw : declared) {
            String reference = Copies.trimmed(raw);
            int at = reference.lastIndexOf('@');
            if (at <= 0 || at == reference.length() - 1) {
                unknown.add(reference);
                continue;
            }

            // 解析 @ 后面的主版本号，非数字一律当成非法声明
            String id = reference.substring(0, at).strip();
            int major;
            try {
                major = Integer.parseInt(reference.substring(at + 1).strip());
            } catch (NumberFormatException malformed) {
                unknown.add(reference);
                continue;
            }

            // 对照已发布清单：查不到算 unknown，主版本不一致算 missing
            Optional<Contract> contract = find(id);
            if (contract.isEmpty()) {
                unknown.add(reference);
            } else if (contract.get().getMajor() != major) {
                missing.add(reference);
            }
        }

        if (missing.isEmpty() && unknown.isEmpty()) {
            return Check.ok();
        }
        return new Check(false, missing, unknown);
    }

    /**
     * 导出供诊断页展示的契约对照表（key 为 id@major，value 为能力说明）
     */
    public static Map<String, String> catalogue() {
        Map<String, String> map = new LinkedHashMap<>();
        for (Contract contract : publishedContracts()) {
            map.put(contract.reference(), contract.getSummary());
        }
        return map;
    }
}
