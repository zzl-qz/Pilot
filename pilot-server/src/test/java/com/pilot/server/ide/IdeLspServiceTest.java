package com.pilot.server.ide;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
                  { "range": { "start": { "line": 4, "character": 8 } }, "severity": 1, "code": "TS2304", "source": "ts", "message": "Cannot find name 'foo'" },
                  { "range": { "start": { "line": 9, "character": 0 } }, "severity": 2, "source": "jdtls", "message": "Unused import" }
                ]
                """);
        List<JsonNode> list = List.of(raw.get(0), raw.get(1));
        List<IdeIntelligenceService.DiagnosticItem> items = IdeLspService.parseDiagnostics("src/App.ts", list);
        assertEquals(2, items.size());
        assertEquals("error", items.get(0).severity());
        assertEquals(5, items.get(0).line());
        assertEquals(9, items.get(0).column());
        assertEquals("TS2304", items.get(0).code());
        assertEquals("warning", items.get(1).severity());
        assertEquals("jdtls", items.get(1).source());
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
}
