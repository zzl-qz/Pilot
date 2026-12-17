package com.pilot.core.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 验证 Go 与 Rust 符号提取器在无原生 AST 依赖时也能准确抽取类型、方法、测试并支撑 CodeGraph 影响半径分析。 */
class GoRustSymbolExtractorTest {
    @TempDir
    Path workspace;

    @Test
    void extractsGoStructsInterfacesReceiverMethodsAndTestsWithRawBacktickStrings() throws Exception {
        write("cmd/server/main.go", """
            package main

            type GatewayConfig struct {
                Port int
            }

            type Router interface {
                Dispatch(path string) error
            }

            func (c *GatewayConfig) ListenAddr() string {
                raw := `\\escaped\\ not really escaped { fake } func Fake() {}`
                return raw
            }

            func main() {}
            """);
        write("cmd/server/main_test.go", """
            package main

            import "testing"

            func TestListenAddr(t *testing.T) {
                cfg := &GatewayConfig{Port: 8080}
                _ = cfg.ListenAddr()
            }
            """);

        CodeIndex index = new CodeIndex(workspace, List.of(new GoSymbolExtractor()));
        assertEquals(2, index.refreshWorkspace());

        SymbolEntry config = index.findDefinitions("GatewayConfig").getFirst();
        assertEquals(SymbolKind.CLASS, config.kind());
        assertEquals(3, config.startLine());
        assertEquals(5, config.endLine());

        SymbolEntry router = index.findDefinitions("Router").getFirst();
        assertEquals(SymbolKind.INTERFACE, router.kind());

        SymbolEntry method = index.findDefinitions("ListenAddr").getFirst();
        assertEquals(SymbolKind.METHOD, method.kind());
        assertEquals("GatewayConfig", method.containerName());
        assertTrue(index.findDefinitions("Fake").isEmpty(), "Go 原始反引号字符串内部不能被误识别为函数");

        SymbolEntry testFn = index.findDefinitions("TestListenAddr").getFirst();
        assertEquals(SymbolKind.TEST, testFn.kind());

        CodeGraph graph = new CodeGraph(index);
        ImpactReport report = graph.analyzeImpactRadius("ListenAddr");
        assertTrue(report.affectedTestFiles().contains("cmd/server/main_test.go"),
            report.affectedTestFiles().toString());
    }

    @Test
    void extractsRustStructsTraitsImplMethodsAndTestsWithoutLifetimeMaskingBug() throws Exception {
        write("crates/core/src/engine.rs", """
            pub struct Engine<'a> {
                label: &'a str,
            }

            pub trait Runner {
                fn start(&self);
            }

            impl<'a> Engine<'a> {
                pub async fn process_batch(&self, tag: &'a str) -> char {
                    let ch = 'x';
                    ch
                }
            }

            #[test]
            fn test_process_batch() {
                let _ = "ok";
            }
            """);

        CodeIndex index = new CodeIndex(workspace, List.of(new RustSymbolExtractor()));
        assertEquals(1, index.refreshWorkspace());

        SymbolEntry engine = index.findDefinitions("Engine").getFirst();
        assertEquals(SymbolKind.CLASS, engine.kind());

        SymbolEntry runner = index.findDefinitions("Runner").getFirst();
        assertEquals(SymbolKind.INTERFACE, runner.kind());

        SymbolEntry method = index.findDefinitions("process_batch").getFirst();
        assertEquals(SymbolKind.METHOD, method.kind());
        assertEquals("Engine", method.containerName());

        SymbolEntry testFn = index.findDefinitions("test_process_batch").getFirst();
        assertEquals(SymbolKind.TEST, testFn.kind());

        List<String> masked = BraceBlockSupport.stripCommentsAndStrings(
            List.of("pub fn parse<'a>(input: &'a str) -> char { let c = 'z'; parse_inner(input) }"), "rs");
        assertTrue(masked.getFirst().contains("parse_inner"), "Rust 生命周期参数 'a 不能吞掉后续代码: " + masked.getFirst());
        assertFalse(masked.getFirst().contains("'z'"), masked.getFirst());
    }

    private void write(String relativePath, String content) throws Exception {
        Path target = workspace.resolve(relativePath);
        Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
    }
}
