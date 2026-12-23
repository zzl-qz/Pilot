package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;

class IdeLspServiceTest {

    @TempDir
    Path temp;

    @Test
    void extractsHoverMarkdownAcrossMarkupContentAndMarkedStringArray() {
        JsonNode markup = Jsons.readTree("""
            { "contents": { "kind": "markdown", "value": "```java\\nint computeTotal(int[] prices)\\n```\\n计算含税总价" } }
            """);
        String md = IdeLspService.extractHoverMarkdown(markup);
        assertTrue(md.contains("int computeTotal"));
        assertTrue(md.contains("计算含税总价"));

        JsonNode arr = Jsons.readTree("""
            { "contents": [ { "language": "typescript", "value": "function sum(a: number): number" }, "Returns sum" ] }
            """);
        String arrMd = IdeLspService.extractHoverMarkdown(arr);
        assertTrue(arrMd.contains("```typescript"));
        assertTrue(arrMd.contains("Returns sum"));
        assertEquals("", IdeLspService.extractHoverMarkdown(null));
    }

    @Test
    void parsesCodeActionsMatchingTargetDocumentUriAcrossChangesAndDocumentChanges() throws Exception {
        Path target = Files.writeString(temp.resolve("Order.java"), "class Order {}\n");
        String uri = target.toAbsolutePath().normalize().toUri().toString();
        JsonNode payload = Jsons.readTree(
            """
                [
                  {
                    "title": "Import 'List' (java.util)",
                    "kind": "quickfix",
                    "isPreferred": true,
                    "edit": {
                      "changes": {
                        "%s": [
                          { "range": { "start": { "line": 0, "character": 0 }, "end": { "line": 0, "character": 0 } }, "newText": "import java.util.List;\\n" }
                        ]
                      }
                    }
                  },
                  {
                    "title": "Unrelated file edit",
                    "kind": "quickfix",
                    "edit": { "changes": { "file:///other/Other.java": [] } }
                  }
                ]
                """
                .formatted(uri));

        List<IdeLspService.CodeActionItem> actions = IdeLspService.parseCodeActions(payload, target);
        assertEquals(1, actions.size());
        assertEquals("Import 'List' (java.util)", actions.get(0).title());
        assertTrue(actions.get(0).isPreferred());
        assertEquals(1, actions.get(0).edits().size());
        assertEquals(1, actions.get(0).edits().get(0).startLine());
        assertEquals("import java.util.List;\n", actions.get(0).edits().get(0).newText());
    }

    @Test
    void mapsLspPublishDiagnosticsToIdeDiagnosticItems() {
        JsonNode raw = Jsons.readTree(
            """
                [
                  { "range": { "start": { "line": 4, "character": 8 }, "end": { "line": 4, "character": 11 } }, "severity": 1, "code": "TS2304", "source": "ts", "message": "Cannot find name 'foo'" },
                  { "range": { "start": { "line": 9, "character": 0 } }, "severity": 2, "source": "jdtls", "message": "Unused import" },
                  { "range": { "start": { "line": 2, "character": 12 }, "end": { "line": 4, "character": 3 } }, "severity": 3, "source": "pyright", "message": "Multi-line diagnostic" }
                ]
                """);
        List<JsonNode> list = List.of(raw.get(0), raw.get(1), raw.get(2));
        List<IdeIntelligenceService.DiagnosticItem> items = IdeLspService.parseDiagnostics("src/App.ts", list);
        assertEquals(3, items.size());
        assertEquals("error", items.get(0).severity());
        assertEquals(5, items.get(0).line());
        assertEquals(9, items.get(0).column());
        assertEquals(5, items.get(0).endLine());
        assertEquals(12, items.get(0).endColumn());
        assertEquals("TS2304", items.get(0).code());

        assertEquals("warning", items.get(1).severity());
        assertEquals("jdtls", items.get(1).source());
        assertNull(items.get(1).endLine());
        assertNull(items.get(1).endColumn());

        assertEquals("info", items.get(2).severity());
        assertEquals(3, items.get(2).line());
        assertEquals(13, items.get(2).column());
        assertEquals(5, items.get(2).endLine());
        assertEquals(4, items.get(2).endColumn());
    }

    @Test
    void returnsCrossPlatformInstallHintsAcrossMacWindowsAndLinux() {
        String macJava = IdeLspService.friendlyInstallCommand("java", "Mac OS X");
        String winJava = IdeLspService.friendlyInstallCommand("java", "Windows 11");
        String linuxJava = IdeLspService.friendlyInstallCommand("java", "Linux");
        String otherJava = IdeLspService.friendlyInstallCommand("java", "FreeBSD");

        assertTrue(macJava.contains("brew install jdtls"), macJava);
        assertFalse(winJava.contains("brew"), "Windows 指引不应硬编码 brew: " + winJava);
        assertTrue(winJava.contains("scoop install jdtls") && winJava.contains("PATH"), winJava);
        assertFalse(linuxJava.contains("brew"), "Linux 指引不应硬编码 brew: " + linuxJava);
        assertTrue(linuxJava.contains("jdtls"), linuxJava);
        assertFalse(otherJava.contains("brew"), otherJava);
        assertTrue(otherJava.contains("jdtls"), otherJava);

        String winCpp = IdeLspService.friendlyInstallCommand("cpp", "Windows 10");
        String linuxCpp = IdeLspService.friendlyInstallCommand("cpp", "Linux");
        String macCpp = IdeLspService.friendlyInstallCommand("cpp", "Mac OS X");
        assertTrue(winCpp.contains("winget") && !winCpp.contains("brew"), winCpp);
        assertTrue(linuxCpp.contains("apt") && !linuxCpp.contains("brew"), linuxCpp);
        assertTrue(macCpp.contains("brew"), macCpp);

        assertEquals("npm i -g typescript typescript-language-server",
            IdeLspService.friendlyInstallCommand("typescript", "Windows 11"));
        assertEquals("", IdeLspService.friendlyInstallCommand("unknown", "Linux"));
    }

    @Test
    void statusListsMajorLanguagesGracefullyEvenWhenNoServersInstalled() throws Exception {
        try (IdeLspService service = new IdeLspService()) {
            IdeLspService.LspStatusResponse status = service.status(temp);
            assertFalse(status.servers().isEmpty());
            assertTrue(status.servers().stream().anyMatch(s -> "java".equals(s.language())));
            assertTrue(status.servers().stream().anyMatch(s -> "typescript".equals(s.language())));
        }
    }

    @Test
    void parsesDocumentChangesAndEnforcesConstructorAssertions() throws Exception {
        Path target = Files.writeString(temp.resolve("Demo.ts"), "const x = 1;\n");
        String uri = target.toAbsolutePath().normalize().toUri().toString();
        JsonNode payload = Jsons.readTree("""
            [
              {
                "title": "Fix via documentChanges",
                "kind": "quickfix",
                "edit": {
                  "documentChanges": [
                    {
                      "textDocument": { "uri": "%s" },
                      "edits": [
                        { "range": { "start": { "line": 0, "character": 6 }, "end": { "line": 0, "character": 7 } }, "newText": "count" }
                      ]
                    }
                  ]
                }
              }
            ]
            """.formatted(uri));

        List<IdeLspService.CodeActionItem> actions = IdeLspProtocolCodec.parseCodeActions(payload, target);
        assertEquals(1, actions.size());
        assertEquals("Fix via documentChanges", actions.get(0).title());
        assertEquals(7, actions.get(0).edits().get(0).startColumn());
        assertEquals("count", actions.get(0).edits().get(0).newText());

        assertThrows(IllegalArgumentException.class, () -> new IdeLspService(null, false));
        assertThrows(IllegalArgumentException.class, () -> new IdeLspController(null, null));
    }
}
