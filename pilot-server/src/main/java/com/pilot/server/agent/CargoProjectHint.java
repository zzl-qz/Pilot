package com.pilot.server.agent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import lombok.extern.slf4j.Slf4j;

/**
 * Rust 项目验证命令提示：识别根 {@code Cargo.toml} 的 {@code [workspace]} 成员与根级 {@code tests/} 集成测试。
 *
 * <p>{@code cargo test -p <crate>} 只跑单个成员，既不会覆盖依赖它的其他 crate，也不会运行根 package 的
 * {@code tests/} 集成测试；只给泛化的「cargo test」提示时，模型改完底层 crate 往往用窄范围测试收尾而漏掉跨 crate 回归。
 */
@Slf4j
final class CargoProjectHint {
    static final String MANIFEST = "Cargo.toml";
    private static final String INTEGRATION_TESTS_DIR = "tests";
    private static final String WORKSPACE_TABLE = "[workspace]";
    private static final String WORKSPACE_SUBTABLE_PREFIX = "[workspace.";
    private static final String MEMBERS_KEY = "members";
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final int MAX_LISTED_MEMBERS = 6;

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

    static Layout detect(Path root) {
        boolean rootTests = Files.isDirectory(root.resolve(INTEGRATION_TESTS_DIR));
        List<String> lines = readManifestLines(root.resolve(MANIFEST));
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

    /** 只解析 {@code [workspace]} 表内的 members 数组（支持单行与多行写法），遇到下一个表头即停止。 */
    private static List<String> parseMembers(List<String> lines, int start) {
        List<String> members = new ArrayList<>();
        boolean inMembers = false;
        for (int i = start; i < lines.size(); i++) {
            String line = stripComment(lines.get(i));
            if (!inMembers && line.startsWith("[")) {
                break;
            }
            if (!inMembers) {
                int equals = line.indexOf('=');
                if (equals < 0 || !MEMBERS_KEY.equals(line.substring(0, equals).strip())) {
                    continue;
                }
                inMembers = true;
                line = line.substring(equals + 1);
            }
            collectQuoted(line, members);
            if (line.indexOf(']') >= 0) {
                break;
            }
        }
        return List.copyOf(members);
    }

    private static void collectQuoted(String line, List<String> target) {
        int position = 0;
        while (position < line.length()) {
            char quote = line.charAt(position);
            if (quote != '"' && quote != '\'') {
                position++;
                continue;
            }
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

    /** 去掉 TOML 行尾注释；成员路径里不会出现 #，按首个 # 截断即可。 */
    private static String stripComment(String line) {
        int hash = line.indexOf('#');
        return (hash >= 0 ? line.substring(0, hash) : line).strip();
    }

    private static String memberSummary(List<String> members) {
        if (members.isEmpty()) {
            return "";
        }
        String listed = String.join("、", members.subList(0, Math.min(members.size(), MAX_LISTED_MEMBERS)));
        String more = members.size() > MAX_LISTED_MEMBERS ? " 等 " + members.size() + " 项" : "";
        return "（成员：" + listed + more + "）";
    }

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
