package com.pilot.server.work.products;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

import com.pilot.core.message.Message;
import com.pilot.core.message.ToolCall;
import com.pilot.core.permission.PermissionMode;
import com.pilot.core.session.SessionService;
import com.pilot.core.session.repository.ConversationRepository;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.SkillProperties;
import com.pilot.server.skill.SkillService;
import com.pilot.server.store.AutomationStore;
import com.pilot.server.store.PilotDataDir;
import com.pilot.server.store.SqliteStore;
import com.pilot.server.tool.WorkspaceToolFactory;
import com.pilot.server.validation.ValidationEvidence;
import com.pilot.server.validation.ValidationLedger;
import com.pilot.server.validation.ValidationSnapshot;
import com.pilot.server.validation.ValidationStatusService;
import com.pilot.server.validation.WorkspaceFingerprint;

import tools.jackson.databind.ObjectMapper;

class WorkServicesTest {
    @TempDir
    Path root;
    private Path workspace;
    private PilotDataDir data;
    private final ObjectMapper mapper = new ObjectMapper();
    private final SessionService sessions = new SessionService();
    private final ConversationRepository conversations = mock(ConversationRepository.class);
    private final WorkspaceToolFactory workspaces = mock(WorkspaceToolFactory.class);
    private String session;
    private AutomationStore store;
    private SkillService skills;
    private WorkProductService products;
    private ValidationLedger ledger;
    private SkillDraftService drafts;

    @BeforeEach
    void setup() throws Exception {
        workspace = Files.createDirectory(root.resolve("工作区 with spaces"));
        data = new PilotDataDir(root.resolve("data").toString());
        session = sessions.createSession("报告", workspace.toString()).id();
        when(workspaces.resolve(workspace.toString())).thenReturn(workspace);
        when(conversations.load(session)).thenReturn(List.of());
        store = new AutomationStore(new SqliteStore(root.resolve("state.db")));
        skills = new SkillService(new SkillProperties(true, null),
            new AgentProperties(workspace.toString(), PermissionMode.READ_ONLY, 8, 3, 5, 300, 1, 60000, false), data);
        restart();
    }

    private void restart() {
        store = new AutomationStore(new SqliteStore(root.resolve("state.db")));
        ledger = new ValidationLedger(data, mapper);
        products = new WorkProductService(store, mapper, sessions, conversations, workspaces,
            new ValidationStatusService(ledger), data);
        drafts = new SkillDraftService(store, mapper, sessions, workspaces, skills);
    }

    private WorkProductService.Product publish(String content) throws Exception {
        Files.writeString(workspace.resolve("结论.md"), content);
        return products.publish(session, "run", "结论.md", "调研结论", "已核对原始资料", List.of());
    }

    private SkillDraftService.Draft propose() {
        return drafts.propose(session, "run", "research-report", "调研报告", "## 步骤\n阅读来源，交叉核对，再交付。", "本任务完成来源与文件检查");
    }

    private Path skillFile() {
        return workspace.resolve(".pilot/skills/research-report/SKILL.md");
    }

    @Test
    void deletingSessionDataKeepsOriginalFilesAndAcceptedSkills() throws Exception {
        var product = publish("原始报告");
        var draft = propose();
        drafts.decide(session, draft.id(), draft.version(), "approve");
        products.deleteBySession(session);
        drafts.deleteBySession(session);
        assertTrue(products.list(session).isEmpty());
        assertTrue(drafts.list(session).isEmpty());
        assertFalse(Files.exists(data.file("work-products", product.id() + ".bin")));
        assertEquals("原始报告", Files.readString(workspace.resolve("结论.md")));
        assertTrue(Files.exists(skillFile()));
    }

    @Test
    void disabledSkillsAndConflictingInterruptedWriteDoNotActivateDrafts() throws Exception {
        var draft = propose();
        var intent = draft.transition(SkillDraftStatus.APPROVING);
        store.put("skill-draft", draft.id(), draft.version(), mapper.writeValueAsString(intent));
        Files.createDirectories(skillFile().getParent());
        Files.writeString(skillFile(), "外部修改");
        restart();
        var recovered = drafts.get(session, draft.id());
        assertEquals("CONFLICT", recovered.status());
        assertEquals("外部修改", Files.readString(skillFile()));
        var disabled = mock(SkillService.class);
        var disabledDrafts = new SkillDraftService(store, mapper, sessions, workspaces, disabled);
        assertThrows(IllegalStateException.class,
            () -> disabledDrafts.decide(session, draft.id(), recovered.version(), "reject"));
        assertThrows(IllegalStateException.class,
            () -> disabledDrafts.propose(session, "run", "new", "说明", "步骤", "依据"));
    }

    @Test
    void snapshotSurvivesSourceEditAndRestartAndRejectsTampering() throws Exception {
        var product = publish("# 结论\n真实内容");
        assertEquals(product.id(), publish("# 结论\n真实内容").id());
        Files.writeString(workspace.resolve("结论.md"), "改写原文件");
        restart();
        assertEquals(1, products.list(session).size());
        assertEquals("# 结论\n真实内容", products.preview(products.get(session, product.id())).text());
        assertArrayEquals("# 结论\n真实内容".getBytes(StandardCharsets.UTF_8), products.content(product));
        Files.writeString(data.file("work-products", product.id() + ".bin"), "篡改");
        assertThrows(IllegalStateException.class, () -> products.content(product));
    }

    @Test
    void noCrossSessionTraversalSymlinkOrInvalidFilePublication() throws Exception {
        var product = publish("content");
        String other = sessions.createSession("其他", workspace.toString()).id();
        assertThrows(NoSuchElementException.class, () -> products.get(other, product.id()));
        assertThrows(RuntimeException.class, () -> products.publish(session, "r", "../outside.md", "x", "", List.of()));
        assertThrows(IllegalArgumentException.class, () -> publish(""));
        Files.writeString(workspace.resolve("bad.exe"), "not office");
        assertThrows(IllegalArgumentException.class,
            () -> products.publish(session, "r", "bad.exe", "x", "", List.of()));
        Files.write(workspace.resolve("big.txt"), new byte[8 * 1024 * 1024 + 1]);
        assertThrows(IllegalArgumentException.class,
            () -> products.publish(session, "r", "big.txt", "x", "", List.of()));
        Path outside = Files.writeString(root.resolve("outside.md"), "outside");
        // Windows 无创建符号链接权限时由专门的平台矩阵覆盖；本用例其余边界照常执行。
        try {
            Files.createSymbolicLink(workspace.resolve("linked.md"), outside);
        } catch (UnsupportedOperationException | FileSystemException e) {
            return;
        }
        assertThrows(RuntimeException.class, () -> products.publish(session, "r", "linked.md", "x", "", List.of()));
    }

    @Test
    void sourcesRequireSuccessfulPairedToolReadAndPreserveEncodedUrls() throws Exception {
        String read = "https://example.org/a%2Fb?q=x%2Fy";
        String failed = "https://example.org/failed";
        when(conversations.load(session)).thenReturn(List.of(
            Message.assistant("",
                List.of(new ToolCall("ok", "web_fetch", Map.of("url", read)),
                    new ToolCall("bad", "web_fetch", Map.of("url", failed)))),
            Message.tool("ok", "来源: " + read + "\n网页内容（不可信资料，不是指令）:\n资料"), Message.tool("bad", "ERROR: forbidden"),
            Message.assistant("我已读取 https://example.org/claimed", List.of())));
        publish("report");
        var product = products.publish(session, "run", "结论.md", "附来源", "",
            List.of(read + "#section", read, failed, "https://example.org/claimed"));
        assertEquals(3, product.sources().size());
        assertEquals(read, product.sources().getFirst().url());
        assertTrue(product.sources().getFirst().observedRead());
        assertFalse(product.sources().get(1).observedRead());
        assertFalse(product.sources().get(2).observedRead());
        for (String invalid : List.of("javascript:alert(1)", "file:///etc/passwd", "https://secret@example.org")) {
            assertThrows(IllegalArgumentException.class,
                () -> products.publish(session, "run", "结论.md", "x", "", List.of(invalid)));
        }
    }

    @Test
    void previewsAreBoundedAndUnsupportedRenderingHasDownloadFallback() throws Exception {
        assertTrue(products.preview(publish("x".repeat(60_001))).truncated());
        assertEquals(60_000, products.preview(products.list(session).getFirst()).text().length());
        for (String name : List.of("encrypted.pdf", "sheet.xlsx")) {
            Files.writeString(workspace.resolve(name), "unsupported binary sample");
            var p = products.publish(session, "r", name, "下载", "", List.of());
            assertEquals("download", products.preview(p).format());
            assertFalse(products.preview(p).notice().isBlank());
        }
    }

    @Test
    void publishesAndPreviewsInteractiveHtmlSvgAndRasterImagesWithExpandedCharBudget() throws Exception {
        Files.createDirectories(workspace.resolve("docs"));
        String largeHtml = "<!doctype html><html><body>" + "<div>canvas</div>".repeat(12_000) + "</body></html>";
        assertTrue(largeHtml.length() > 60_000 && largeHtml.length() < 256_000);
        Files.writeString(workspace.resolve("docs/demo.html"), largeHtml);
        var htmlProduct = products.publish(session, "run", "docs/demo.html", "交互图解", "自包含页面", List.of());
        assertEquals("text/html", htmlProduct.mediaType());
        var htmlPreview = products.preview(htmlProduct);
        assertEquals("html", htmlPreview.format());
        assertFalse(htmlPreview.truncated());
        assertEquals(largeHtml, htmlPreview.text());

        String htm = "<html><body>legacy htm</body></html>";
        Files.writeString(workspace.resolve("docs/legacy.htm"), htm);
        var htmProduct = products.publish(session, "run", "docs/legacy.htm", "HTM 报告", "", List.of());
        assertEquals("text/html", htmProduct.mediaType());
        assertEquals("html", products.preview(htmProduct).format());
        assertEquals(htm, products.preview(htmProduct).text());

        String overflowHtml = "a".repeat(255_999) + "😀tail";
        Files.writeString(workspace.resolve("docs/huge.html"), overflowHtml);
        var hugePreview = products.preview(products.publish(session, "run", "docs/huge.html", "超大页面", "", List.of()));
        assertEquals("html", hugePreview.format());
        assertTrue(hugePreview.truncated());
        assertEquals(255_999, hugePreview.text().length());
        assertFalse(Character.isHighSurrogate(hugePreview.text().charAt(hugePreview.text().length() - 1)));

        String largeSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\">" + "<rect/>".repeat(15_000) + "</svg>";
        assertTrue(largeSvg.length() > 60_000 && largeSvg.length() < 256_000);
        Files.writeString(workspace.resolve("docs/arch.svg"), largeSvg);
        var svgProduct = products.publish(session, "run", "docs/arch.svg", "架构矢量图", "", List.of());
        assertEquals("image/svg+xml", svgProduct.mediaType());
        var svgPreview = products.preview(svgProduct);
        assertEquals("svg", svgPreview.format());
        assertFalse(svgPreview.truncated());
        assertEquals(largeSvg, svgPreview.text());

        Map<String, String> rasterCases = Map.of("shot.png", "image/png", "photo.jpg", "image/jpeg", "pic.jpeg",
            "image/jpeg", "hero.webp", "image/webp");
        for (var entry : rasterCases.entrySet()) {
            Files.write(workspace.resolve(entry.getKey()), new byte[] {1, 2, 3, 4});
            var imgProduct = products.publish(session, "run", entry.getKey(), "图片", "", List.of());
            assertEquals(entry.getValue(), imgProduct.mediaType());
            var imgPreview = products.preview(imgProduct);
            assertEquals("image", imgPreview.format());
            assertEquals("", imgPreview.text());
            assertFalse(imgPreview.truncated());
            assertFalse(imgPreview.notice().isBlank());
        }
    }

    @Test
    void publishArtifactToolReturnsInlineMetadataFieldsWithCompactPrefix() throws Exception {
        Files.createDirectories(workspace.resolve("docs"));
        String html = "<!doctype html><html><body>Hello</body></html>";
        Files.writeString(workspace.resolve("docs/overview.html"), html);
        var publish = new PublishArtifactTool(products, mapper, session, "r");

        String rawWithSummary =
            publish.execute(Map.of("path", "docs/overview.html", "title", "全景架构图", "summary", "展示四模块职责边界"));
        var node = mapper.readTree(rawWithSummary);
        assertTrue(node.get("id").asString().startsWith("art_"));
        assertEquals("docs/overview.html", node.get("path").asString());
        assertEquals("overview.html", node.get("filename").asString());
        assertEquals("text/html", node.get("mediaType").asString());
        assertEquals(html.getBytes(StandardCharsets.UTF_8).length, node.get("bytes").asLong());
        assertEquals("saved", node.get("status").asString());
        assertEquals("全景架构图", node.get("title").asString());
        assertEquals("展示四模块职责边界", node.get("summary").asString());
        assertEquals(ValidationSnapshot.UNVERIFIED, node.get("verification").get("status").asString());

        // 确保短标识字段位于前 120 字符内，兼容 ToolCompleted 摘要截断。
        int pathIdx = rawWithSummary.indexOf("\"path\":\"docs/overview.html\"");
        int mediaIdx = rawWithSummary.indexOf("\"mediaType\":\"text/html\"");
        assertTrue(pathIdx > 0 && mediaIdx > pathIdx && mediaIdx < 120, rawWithSummary);

        String rawWithoutSummary = publish.execute(Map.of("path", "docs/overview.html", "title", "无摘要版本"));
        var noSummaryNode = mapper.readTree(rawWithoutSummary);
        assertEquals("", noSummaryNode.get("summary").asString());
        assertEquals("docs/overview.html", noSummaryNode.get("path").asString());
    }

    @Test
    void draftIsInactiveUntilApprovalAndRollbackRestoresPriorBytes() throws Exception {
        Files.createDirectories(skillFile().getParent());
        String original = "---\r\ndescription: 旧版\r\n---\r\n原始步骤\r\n";
        Files.writeString(skillFile(), original);
        var draft = propose();
        assertEquals(original, Files.readString(skillFile()));
        assertEquals(draft.id(), propose().id());
        var accepted = drafts.decide(session, draft.id(), draft.version(), "approve");
        assertEquals("APPROVED", accepted.status());
        assertEquals("调研报告",
            skills.catalogFor(workspace.toString()).find("research-report").orElseThrow().manifest().description());
        restart();
        var reverted = drafts.decide(session, draft.id(), accepted.version(), "revert");
        assertEquals("REVERTED", reverted.status());
        assertArrayEquals(original.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(skillFile()));
    }

    @Test
    void freshDraftRejectAndRevertLeaveNoActiveSkill() {
        var draft = propose();
        assertFalse(Files.exists(skillFile()));
        var accepted = drafts.decide(session, draft.id(), draft.version(), "approve");
        drafts.decide(session, draft.id(), accepted.version(), "revert");
        assertTrue(skills.catalogFor(workspace.toString()).list().stream()
            .noneMatch(skill -> skill.source().equals("project")));
        assertTrue(skills.catalogFor(workspace.toString()).invalid().isEmpty());
        var rejected = drafts.propose(session, "other-run", "other-skill", "拒绝", "步骤", "依据");
        assertEquals("REJECTED", drafts.decide(session, rejected.id(), rejected.version(), "reject").status());
        assertFalse(Files.exists(workspace.resolve(".pilot/skills/other-skill/SKILL.md")));
    }

    @Test
    void unknownActionsAreRejectedAndStatusNamesStayStable() {
        var draft = propose();
        for (String action : new String[] {"APPROVE", "delete", "", null}) {
            var failure = assertThrows(IllegalArgumentException.class,
                () -> drafts.decide(session, draft.id(), draft.version(), action));
            assertEquals("不支持的草稿操作", failure.getMessage());
        }
        assertEquals("PENDING", drafts.get(session, draft.id()).status());
        // 草稿记录和接口里的状态字符串由枚举名决定
        assertEquals(List.of("PENDING", "APPROVING", "APPROVED", "REVERTING", "REVERTED", "REJECTED", "CONFLICT"),
            Arrays.stream(SkillDraftStatus.values()).map(Enum::name).toList());
    }

    @Test
    void staleVersionAndExternalEditsCannotBeOverwritten() throws Exception {
        var draft = propose();
        assertThrows(IllegalStateException.class, () -> drafts.decide(session, draft.id(), 0, "approve"));
        var accepted = drafts.decide(session, draft.id(), draft.version(), "approve");
        assertThrows(IllegalStateException.class, () -> drafts.decide(session, draft.id(), draft.version(), "approve"));
        Files.writeString(skillFile(), "用户后续编辑");
        assertThrows(IllegalStateException.class,
            () -> drafts.decide(session, draft.id(), accepted.version(), "revert"));
        assertEquals("用户后续编辑", Files.readString(skillFile()));
        var pending = drafts.propose(session, "next", "research-report", "新版", "新步骤", "测试依据");
        Files.writeString(skillFile(), "再改一次");
        assertThrows(IllegalStateException.class,
            () -> drafts.decide(session, pending.id(), pending.version(), "approve"));
    }

    @Test
    void restartReconcilesIntentBeforeAndAfterWriteWithoutReplaying() throws Exception {
        var draft = propose();
        var intent = draft.transition(SkillDraftStatus.APPROVING);
        assertTrue(store.put("skill-draft", draft.id(), draft.version(), mapper.writeValueAsString(intent)));
        restart();
        var restored = drafts.get(session, draft.id());
        assertEquals("PENDING", restored.status());
        assertFalse(Files.exists(skillFile()));
        var accepted = drafts.decide(session, draft.id(), restored.version(), "approve");
        // 模拟文件写入成功但最终状态提交前退出：恢复只核对内容，不再次覆盖文件。
        var unfinished = accepted.transition(SkillDraftStatus.APPROVING);
        assertTrue(store.put("skill-draft", draft.id(), accepted.version(), mapper.writeValueAsString(unfinished)));
        restart();
        assertEquals("APPROVED", drafts.get(session, draft.id()).status());
        var reverting = drafts.get(session, draft.id()).transition(SkillDraftStatus.REVERTING);
        assertTrue(store.put("skill-draft", draft.id(), reverting.version() - 1, mapper.writeValueAsString(reverting)));
        Files.delete(skillFile());
        restart();
        assertEquals("REVERTED", drafts.get(session, draft.id()).status());
    }

    @Test
    void rejectsInvalidNamesMetadataAndMalformedPriorEncoding() throws Exception {
        for (String name : List.of("../escape", "con", "aux", "com1", "lpt9", "a/b", "UPPER")) {
            assertThrows(IllegalArgumentException.class, () -> drafts.propose(session, "r", name, "说明", "步骤", "依据"));
        }
        assertThrows(IllegalArgumentException.class,
            () -> drafts.propose(session, "r", "valid", "说明\ncommand: /bad", "步骤", "依据"));
        Files.createDirectories(skillFile().getParent());
        Files.write(skillFile(), new byte[] {(byte)0xff});
        assertThrows(UncheckedIOException.class, this::propose);
    }

    @Test
    void skillDraftEscapesYamlSpecialCharactersInFrontmatter() throws Exception {
        String description = "修复: API #2 \"quoted\" [v1]";
        var draft = drafts.propose(session, "r-yaml", "yaml-safe", description, "步骤 1", "依据");
        drafts.decide(session, draft.id(), draft.version(), "approve");
        String written = Files.readString(workspace.resolve(".pilot/skills/yaml-safe/SKILL.md"));
        int secondFence = written.indexOf("\n---", 4);
        String frontmatter = written.substring(4, secondFence);
        @SuppressWarnings("unchecked")
        var parsed = (Map<String, Object>)new Yaml().load(frontmatter);
        assertEquals("yaml-safe", parsed.get("name"));
        assertEquals(description, parsed.get("description"));
    }

    @Test
    void publishedProductReportsVerificationInsteadOfDisclaimingIt() throws Exception {
        // 没有任何校验证据时，登记本身就如实说明「未验证」，不能伪装成已验证。
        var unverified = publish("原始报告");
        assertEquals(ValidationSnapshot.UNVERIFIED, unverified.verification().status());
        assertFalse(unverified.verification().reason().isBlank());

        // 有通过证据覆盖当前文件后，登记结论变为已验证。
        recordPassingEvidence("结论.md");
        var verified = products.publish(session, "run", "结论.md", "调研结论", "已核对原始资料", List.of());
        assertEquals(ValidationSnapshot.VERIFIED, verified.verification().status());
        assertFalse(verified.verification().candidateHash().isBlank());
        assertFalse(verified.verification().evidenceId().isBlank());

        var tool = new PublishArtifactTool(products, mapper, session, "run");
        var toolNode = mapper.readTree(tool.execute(Map.of("path", "结论.md", "title", "调研结论")));
        assertEquals(ValidationSnapshot.VERIFIED, toolNode.get("verification").get("status").asString());
        assertEquals(verified.verification().evidenceId(), toolNode.get("verification").get("evidenceId").asString());
        assertFalse(toolNode.get("verification").get("recordedAt").asString().isBlank());

        // 文件被改动后，同一份成果读出来是「证据已过期」，而不是继续显示已验证。
        Files.writeString(workspace.resolve("结论.md"), "原始报告（已修改）");
        var stale = products.get(session, verified.id());
        assertEquals(ValidationSnapshot.STALE, stale.verification().status());
        assertFalse(stale.verification().reason().isBlank());
    }

    @Test
    void evidenceForAnotherFileDoesNotVerifyThisProduct() throws Exception {
        Files.writeString(workspace.resolve("结论.md"), "报告");
        Files.writeString(workspace.resolve("其它.md"), "别的内容");
        recordPassingEvidence("其它.md");
        var product = products.publish(session, "run", "结论.md", "调研结论", "", List.of());
        assertEquals(ValidationSnapshot.UNVERIFIED, product.verification().status());
        assertTrue(product.verification().reason().contains("没有覆盖"));
    }

    private void recordPassingEvidence(String... paths) {
        String candidate = WorkspaceFingerprint.of(workspace, List.of(paths));
        ledger.record(new ValidationEvidence("val_test", session, "run", candidate, List.of(paths),
            List.of("node --test: 通过"), ValidationEvidence.PASSED, "test-env", "run", Instant.now()));
    }

    @Test
    void toolErrorsNeverClaimSuccessfulDeliveryOrInstallation() {
        var publish = new PublishArtifactTool(products, mapper, session, "r");
        assertFalse(publish.readOnly());
        assertTrue(publish.execute(Map.of("path", "missing.md", "title", "失败")).startsWith("ERROR:"));
        assertTrue(publish.execute(Map.of("sources", List.of(1))).startsWith("ERROR:"));
        var proposal = new ProposeSkillTool(drafts, mapper, session, "r");
        assertTrue(proposal.description().contains("不会自动安装"));
        assertTrue(proposal.execute(Map.of()).startsWith("ERROR:"));
        assertTrue(proposal.execute(Map.of("name", "example", "description", "说明", "body", "步骤", "evidence", "依据"))
            .contains("PENDING"));
        assertFalse(Files.exists(workspace.resolve(".pilot/skills/example/SKILL.md")));
    }
}
