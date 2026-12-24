package com.pilot.server.agent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.pilot.kit.util.Checks;

import lombok.extern.slf4j.Slf4j;

/**
 * Rust 项目验证命令提示：识别根 Cargo.toml 的 [workspace] 成员与根级 tests/ 集成测试，
 * 避免模型仅跑单 crate 窄范围测试而漏掉跨 crate 或根集成测试回归。
 */
@Slf4j
final class CargoProjectHint {

    static final String MANIFEST = "Cargo.toml"; // Rust 根清单文件名
    private static final String INTEGRATION_TESTS_DIR = "tests"; // 根集成测试目录名
    private static final String WORKSPACE_TABLE = "[workspace]"; // workspace 主表头
    private static final String WORKSPACE_SUBTABLE_PREFIX = "[workspace."; // workspace 子表前缀
    private static final String MEMBERS_KEY = "members"; // workspace 成员列表键名
    private static final int MAX_MANIFEST_BYTES = 64 * 1024; // 清单最大读取字节数
    private static final int MAX_LISTED_MEMBERS = 6; // 提示语中最多展开的成员数量

    record Layout(boolean workspace, List<String> members, boolean rootIntegrationTests) {
    }

    private CargoProjectHint() {
    }

    /** 根目录存在 Cargo.toml 时返回验证命令提示（不含工具链后缀）。 */
    static String describe(Path root) {
        Layout layout = detect(root);
        if (layout.workspace()) {
            return "Rust Cargo Workspace" + memberSummary(layout.members())
                + (layout.rootIntegrationTests() ? "，根目录含 `tests/` 集成测试" : "")
                + "：开发期可用 `cargo test -p <crate>` 快速迭代，交付前修改共享/底层 crate 时必须运行 `cargo test --workspace`"
                + "（或对应集成测试目标，如 `cargo test --test <name>`）以覆盖跨 crate 与根 tests/ 集成回归";
        }
        if (layout.rootIntegrationTests()) {
            return "Rust 项目：`cargo test` / `cargo build`；根目录含 `tests/` 集成测试，交付前必须运行完整 `cargo test`"
                + "（勿只跑 `--lib` 或单个过滤用例）以覆盖集成回归";
        }
        return "Rust 项目：`cargo test` / `cargo build`";
    }

    /** 看根目录有没有集成测试，再查清单里是否还声明了其他成员项目。 */
    static Layout detect(Path root) {
        Path checkedRoot = Checks.isNotNull(root, "root 不能为空");
        boolean rootTests = Files.isDirectory(checkedRoot.resolve(INTEGRATION_TESTS_DIR));
        List<String> lines = readManifestLines(checkedRoot.resolve(MANIFEST));
        boolean workspace = false;
        int membersStart = -1;
        for (int i = 0; i < lines.size() && membersStart < 0; i++) {
            String line = stripComment(lines.get(i));
            // [workspace.dependencies] / [workspace.package] 同样只出现在 workspace 根清单里
            workspace |= line.startsWith(WORKSPACE_SUBTABLE_PREFIX);
            if (WORKSPACE_TABLE.equals(line)) {
                workspace = true;
                membersStart = i + 1;
            }
        }
        List<String> members = membersStart < 0 ? List.of() : parseMembers(lines, membersStart);
        return new Layout(workspace, members, rootTests);
    }

    /** 只解析 [workspace] 表内的 members 数组（支持单行与多行写法），遇到下一个表头即停止。 */
    private static List<String> parseMembers(List<String> lines, int start) {
        int memberLine = findMembersLine(lines, start);
        if (memberLine < 0) return List.of();
        List<String> members = new ArrayList<>();
        // 等号后面可能已经列完所有成员，也可能只有一个左括号。
        String firstLine = stripComment(lines.get(memberLine));
        String firstValue = firstLine.substring(firstLine.indexOf('=') + 1);
        collectQuoted(firstValue, members);
        if (firstValue.indexOf(']') >= 0) return List.copyOf(members);
        // 跨行时一直读到右括号，不能把后面的依赖名也当成成员。
        for (int i = memberLine + 1; i < lines.size(); i++) {
            String line = stripComment(lines.get(i));
            collectQuoted(line, members);
            if (line.indexOf(']') >= 0) break;
        }
        return List.copyOf(members);
    }

    /** 只在当前表里找 members，碰到下个表头就停。 */
    private static int findMembersLine(List<String> lines, int start) {
        for (int i = start; i < lines.size(); i++) {
            String line = stripComment(lines.get(i));
            if (line.startsWith("[")) return -1;
            int equals = line.indexOf('=');
            if (equals >= 0 && MEMBERS_KEY.equals(line.substring(0, equals).strip())) return i;
        }
        return -1;
    }

    /** 一行可能列了好几个成员，逐对取出引号里的路径。 */
    private static void collectQuoted(String line, List<String> target) {
        int position = 0;
        while (position < line.length()) {
            char quote = line.charAt(position);
            if (quote != '"' && quote != '\'') {
                position++;
                continue;
            }
            // 开头用哪种引号就找哪种结尾，没配对的半截路径不要用。
            int close = line.indexOf(quote, position + 1);
            if (close < 0) {
                return;
            }
            String value = line.substring(position + 1, close).strip();
            if (!value.isEmpty()) {
                target.add(value);
            }
            position = close + 1;
        }
    }

    private static String stripComment(String line) {
        // 成员路径里不会出现 #，按首个 # 截断行尾注释即可
        int hash = line.indexOf('#');
        return (hash >= 0 ? line.substring(0, hash) : line).strip();
    }

    /** 成员太多时只举前几个，另外告诉模型一共有多少个。 */
    private static String memberSummary(List<String> members) {
        if (members.isEmpty()) {
            return "";
        }
        String listed = String.join("、", members.subList(0, Math.min(members.size(), MAX_LISTED_MEMBERS)));
        String more = members.size() > MAX_LISTED_MEMBERS ? " 等 " + members.size() + " 项" : "";
        return "（成员：" + listed + more + "）";
    }

    /** 只读清单开头来生成项目提示，读不到也不影响后面正常执行。 */
    private static List<String> readManifestLines(Path manifest) {
        try (InputStream in = Files.newInputStream(manifest)) {
            byte[] head = in.readNBytes(MAX_MANIFEST_BYTES);
            return new String(head, StandardCharsets.UTF_8).lines().toList();
        } catch (IOException e) {
            log.debug("无法读取 {}，按普通 Rust 项目提示", manifest, e);
            return List.of();
        }
    }
}
