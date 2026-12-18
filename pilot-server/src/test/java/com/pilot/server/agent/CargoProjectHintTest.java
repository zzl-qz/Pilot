package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CargoProjectHintTest {
    @TempDir
    Path tempRoot;

    @Test
    void workspaceWithRootIntegrationTestsRequiresWorkspaceRegressionBeforeDelivery() throws Exception {
        Path repo = Files.createDirectories(tempRoot.resolve("ripgrep"));
        Files.createDirectories(repo.resolve("tests"));
        Files.writeString(repo.resolve("Cargo.toml"), """
            [package]
            name = "ripgrep"

            [workspace]   # 根 package 同时是 workspace
            members = [
              "crates/globset",
              "crates/grep",  # 注释里的 "crates/ignored" 不应算成员
              'crates/cli',
              "crates/matcher", "crates/pcre2", "crates/printer",
              "crates/regex",
            ]

            [dependencies]
            members = ["not-a-member"]
            """);

        CargoProjectHint.Layout layout = CargoProjectHint.detect(repo);
        assertTrue(layout.workspace());
        assertTrue(layout.rootIntegrationTests());
        assertEquals(List.of("crates/globset", "crates/grep", "crates/cli", "crates/matcher", "crates/pcre2",
            "crates/printer", "crates/regex"), layout.members());

        String hint = RepositoryContext.buildHint(repo, false, cmd -> false);
        assertTrue(hint.startsWith("Rust Cargo Workspace（成员：crates/globset、crates/grep"), hint);
        assertTrue(hint.contains("等 7 项"), hint);
        assertTrue(hint.contains("根目录含 `tests/` 集成测试"), hint);
        assertTrue(hint.contains("`cargo test -p <crate>` 快速迭代"), hint);
        assertTrue(hint.contains("必须运行 `cargo test --workspace`"), hint);
        assertFalse(hint.contains("not-a-member"), hint);
    }

    @Test
    void virtualWorkspaceWithInlineMembersAndCrlfStillDetected() throws Exception {
        Path repo = Files.createDirectories(tempRoot.resolve("virtual"));
        Files.writeString(repo.resolve("Cargo.toml"),
            "[workspace]\r\nmembers = [\"core\", \"cli\"]\r\nresolver = \"2\"\r\n");

        CargoProjectHint.Layout layout = CargoProjectHint.detect(repo);
        assertTrue(layout.workspace());
        assertFalse(layout.rootIntegrationTests());
        assertEquals(List.of("core", "cli"), layout.members());

        String hint = CargoProjectHint.describe(repo);
        assertTrue(hint.contains("（成员：core、cli）"), hint);
        assertTrue(hint.contains("cargo test --workspace"), hint);
        assertFalse(hint.contains("根目录含 `tests/`"), hint);
    }

    @Test
    void singleCrateDistinguishesRootIntegrationTestsFromPlainProject() throws Exception {
        Path withTests = Files.createDirectories(tempRoot.resolve("single-tests"));
        Files.writeString(withTests.resolve("Cargo.toml"), "[package]\nname = \"demo\"\n");
        Files.createDirectories(withTests.resolve("tests"));
        String testsHint = CargoProjectHint.describe(withTests);
        assertTrue(testsHint.contains("根目录含 `tests/` 集成测试，交付前必须运行完整 `cargo test`"), testsHint);
        assertFalse(testsHint.contains("--workspace"), testsHint);

        Path plain = Files.createDirectories(tempRoot.resolve("single-plain"));
        Files.writeString(plain.resolve("Cargo.toml"),
            "[package]\nname = \"demo\"\n[dependencies]\nworkspace = \"1\"\n");
        assertEquals("Rust 项目：`cargo test` / `cargo build`", CargoProjectHint.describe(plain));
    }

    @Test
    void workspaceSubtableWithoutMembersStillCountsAsWorkspace() throws Exception {
        Path repo = Files.createDirectories(tempRoot.resolve("subtable"));
        Files.writeString(repo.resolve("Cargo.toml"),
            "[package]\nname = \"demo\"\n[workspace.dependencies]\nserde = \"1\"\n");

        CargoProjectHint.Layout layout = CargoProjectHint.detect(repo);
        assertTrue(layout.workspace());
        assertTrue(layout.members().isEmpty());
        assertTrue(CargoProjectHint.describe(repo).startsWith("Rust Cargo Workspace："),
            CargoProjectHint.describe(repo));
    }
}
