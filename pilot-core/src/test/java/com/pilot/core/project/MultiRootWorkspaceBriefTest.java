package com.pilot.core.project;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.project.MultiRootWorkspaceBrief.BriefResult;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

class MultiRootWorkspaceBriefTest {

    @Test
    void buildsDeterministicLexicographicalMultiRootBriefWithinBudget(@TempDir Path tempDir) throws Exception {
        Path backend = Files.createDirectories(tempDir.resolve("backend-api"));
        Path frontend = Files.createDirectories(tempDir.resolve("frontend-web"));
        Path mobile = Files.createDirectories(tempDir.resolve("mobile-app"));

        writeFile(backend.resolve("src/OrderController.java"),
            "public class OrderController { public String listOrders() { return \"ok\"; } }\n");
        writeFile(frontend.resolve("src/OrderPage.ts"),
            "export function renderOrderPage(): string { return 'orders'; }\n"
                + "export class OrderApiClient { fetchOrders() { return []; } }\n");
        writeFile(mobile.resolve("lib/OrderScreen.kt"),
            "class OrderScreen { fun loadOrders(): List<String> = emptyList() }\n");

        // 传入不同顺序的 extraRoots，验证输出 100% 字节级一致（字典序稳定）
        BriefResult forward = MultiRootWorkspaceBrief.build(backend, List.of(mobile, frontend), 1_600);
        BriefResult reversed = MultiRootWorkspaceBrief.build(backend, List.of(frontend, mobile), 1_600);

        assertTrue(forward.isMultiRoot());
        assertEquals(forward.renderedText(), reversed.renderedText(), "extraRoots 顺序变化不得影响确定性输出");
        assertTrue(forward.renderedText().length() <= 1_600, "输出长度超预算: " + forward.renderedText().length());

        // 校验跨根路径提示与字典序（frontend-web 在 mobile-app 之前）
        assertTrue(forward.renderedText().contains("[Multi-Root Workspace]"));
        assertTrue(forward.renderedText().contains("backend-api [primary]"));
        assertTrue(forward.renderedText().contains("frontend-web [extra]"));
        assertTrue(forward.renderedText().contains("mobile-app [extra]"));
        assertTrue(forward.renderedText().indexOf("### Extra Root: frontend-web") < forward.renderedText()
            .indexOf("### Extra Root: mobile-app"));
        assertTrue(forward.renderedText().contains("OrderPage.ts"));
        assertTrue(forward.renderedText().contains("OrderScreen.kt"));
    }

    @Test
    void disambiguatesDuplicateBasenamesAndSupportsProjectFolders(@TempDir Path tempDir) throws Exception {
        Path primary = Files.createDirectories(tempDir.resolve("group-a/service"));
        Path extraOne = Files.createDirectories(tempDir.resolve("group-b/service"));
        Path extraTwo = Files.createDirectories(tempDir.resolve("group-c/service"));
        writeFile(extraOne.resolve("README.md"), "# docs\n");
        writeFile(extraTwo.resolve("config.yaml"), "port: 8080\n");

        Project project = new Project("proj-1", "MultiRepo",
            List.of(primary.toString(), extraTwo.toString(), extraOne.toString()), Instant.EPOCH, Instant.EPOCH);
        BriefResult result = MultiRootWorkspaceBrief.buildFromProject(project, 2_000);

        assertTrue(result.isMultiRoot());
        assertEquals(List.of("service", "service-2", "service-3"),
            result.roots().stream().map(MultiRootWorkspaceBrief.RootEntry::alias).toList());
        assertTrue(result.renderedText().contains("README.md"));
        assertTrue(result.renderedText().contains("config.yaml"));
    }

    @Test
    void respectsAgentScopeIsolationAndSingleRootSilence(@TempDir Path tempDir) throws Exception {
        Path primary = Files.createDirectories(tempDir.resolve("primary"));
        Path extra = Files.createDirectories(tempDir.resolve("extra"));
        writeFile(extra.resolve("SecretExtra.java"), "public class SecretExtra {}\n");

        // 单根不注入额外噪声
        assertFalse(MultiRootWorkspaceBrief.build(primary, List.of(), 2_000).isMultiRoot());
        assertEquals("", MultiRootWorkspaceBrief.build(primary, List.of(), 2_000).renderedText());

        // 带 AgentScope 时严禁泄漏 extraRoots
        PathValidator scoped =
            new PathValidator(primary, List.of(extra), AgentScope.readOnly(List.of("src/**"), List.of()));
        BriefResult scopedBrief = MultiRootWorkspaceBrief.buildForValidator(scoped, 2_000);
        assertFalse(scopedBrief.isMultiRoot());
        assertEquals("", scopedBrief.renderedText());
    }

    private static void writeFile(Path target, String content) throws Exception {
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }
}
