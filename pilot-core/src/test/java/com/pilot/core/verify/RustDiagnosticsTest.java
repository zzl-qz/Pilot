package com.pilot.core.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

class RustDiagnosticsTest {
    private static final String CARGO_SUMMARY = "cargo test -p grep-printer → exit 101";
    private static final String RUN_COMMAND_HEADER = """
        隔离：已隔离，macOS Seatbelt（工作区可写）
        ERROR: 命令未成功完成（FAILED）
        命令: cargo test -p grep-printer
        退出码: 101
        输出:
           Compiling grep-printer v0.3.1 (/tmp/rust-case1/crates/printer)
        """;

    @Test
    void pairsRustcTwoLineDiagnosticsWithCodeWithoutCodeAndWindowsPaths() {
        String output = RUN_COMMAND_HEADER + """
            error[E0407]: method `write_multi_line_matches` is not a member of trait `Sink`
               --> crates/printer/src/json.rs:759:5
                |
            759 | /     fn write_multi_line_matches(
                | |_____^ not a member of trait `Sink`

            warning: unused import: `LineStep`
               --> crates/printer/src/json.rs:969:25

            error: expected one of `,` or `}`, found `let`
              --> crates\\printer\\src\\standard.rs:12:9

            error[E0433]: failed to resolve: use of undeclared type `LineStep`
              --> C:\\Users\\dev\\ripgrep\\crates\\printer\\src\\json.rs:766:25

            error: could not compile `grep-printer` (lib) due to 3 previous errors; 1 warning emitted
            """;

        VerifyReport report = new GenericCompilerAdapter().parseOutput(null, output, 101);

        assertFalse(report.isPassed());
        List<TestFailureDetail> failures = report.failures();
        assertEquals(3, failures.size(), failures.toString());
        assertEquals(new TestFailureDetail("rustc", "E0407", "crates/printer/src/json.rs", 759,
            "method `write_multi_line_matches` is not a member of trait `Sink`"), failures.get(0));
        assertEquals(new TestFailureDetail("rustc", "", "crates/printer/src/standard.rs", 12,
            "expected one of `,` or `}`, found `let`"), failures.get(1));
        assertEquals(new TestFailureDetail("rustc", "E0433", "C:/Users/dev/ripgrep/crates/printer/src/json.rs", 766,
            "failed to resolve: use of undeclared type `LineStep`"), failures.get(2));
    }

    @Test
    void keepsCodedRustcErrorWithoutLocationAndHandlesCrlfOutput() {
        String output = "error[E0601]: `main` function not found in crate `demo`\r\n"
            + "error[E0502]: cannot borrow `self.buf` as mutable\r\n  --> src/lib.rs:42:9\r\n";

        List<TestFailureDetail> failures = new GenericCompilerAdapter().parseOutput(null, output, 1).failures();

        assertEquals(2, failures.size(), failures.toString());
        assertEquals("E0601", failures.get(0).testName());
        assertEquals("", failures.get(0).filePath());
        assertEquals(new TestFailureDetail("rustc", "E0502", "src/lib.rs", 42, "cannot borrow `self.buf` as mutable"),
            failures.get(1));
    }

    @Test
    void ignoresLookalikeHeadersThatAreNotRustcDiagnostics() {
        String output = """
            errors: 3
            error[X12]: not a rustc code
               --> src/lib.rs:1:1
            error[E0277]:
               --> src/lib.rs:2:1
            """;

        List<TestFailureDetail> failures = new GenericCompilerAdapter().parseOutput(null, output, 1).failures();

        assertEquals(List.of(new TestFailureDetail("compiler", "", "", 0, "Command exited with code 1")), failures);
    }

    @Test
    void classifiesRustcFailureAsCompilationAndKeepsDistinctSignaturesPerErrorCode() {
        String e0407 = RUN_COMMAND_HEADER + """
            error[E0407]: method `foo` is not a member of trait `Bar`
             --> crates/printer/src/json.rs:930:5
            """;
        String e0433 = RUN_COMMAND_HEADER + """
            error[E0433]: failed to resolve: use of undeclared type `LineStep`
             --> crates/printer/src/json.rs:766:25
            """;
        String e0502 = RUN_COMMAND_HEADER + """
            error[E0502]: cannot borrow `*self` as mutable because it is also borrowed as immutable
             --> crates/printer/src/json.rs:812:13
            """;

        VerificationFailureExtractor.FailureDigest first =
            VerificationFailureExtractor.extract(null, CARGO_SUMMARY, e0407);
        VerificationFailureExtractor.FailureDigest second =
            VerificationFailureExtractor.extract(null, CARGO_SUMMARY, e0433);
        VerificationFailureExtractor.FailureDigest third =
            VerificationFailureExtractor.extract(null, CARGO_SUMMARY, e0502);

        for (VerificationFailureExtractor.FailureDigest digest : List.of(first, second, third)) {
            assertTrue(digest.formatted().contains("category=COMPILATION_OR_SYNTAX"), digest.formatted());
            assertFalse(digest.formatted().contains("命令未成功完成"), digest.formatted());
        }
        assertTrue(first.formatted().contains("rustc#E0407 (crates/printer/src/json.rs:930)"), first.formatted());
        assertEquals(3, Set.of(first.signature(), second.signature(), third.signature()).size(),
            "不同错误码必须产生不同签名，避免误判同一错误连续失败");
        VerificationFailureExtractor.FailureDigest windowsRepeat = VerificationFailureExtractor.extract(null,
            CARGO_SUMMARY, e0407.replace("crates/printer/src/json.rs", "crates\\printer\\src\\json.rs"));
        assertEquals(first.signature(), windowsRepeat.signature(), "同一错误在 Windows 路径下应保持相同签名");
    }

    @Test
    void separatesDifferentFilesWithSameRustcErrorCode() {
        String json = "error[E0502]: cannot borrow `x` as mutable\n --> crates/printer/src/json.rs:10:5\n";
        String standard = "error[E0502]: cannot borrow `x` as mutable\n --> crates/printer/src/standard.rs:10:5\n";

        assertNotEquals(VerificationFailureExtractor.extract(null, CARGO_SUMMARY, json).signature(),
            VerificationFailureExtractor.extract(null, CARGO_SUMMARY, standard).signature());
    }

    @Test
    void extractsCargoTestPanicsWithTestNameLocationAndMessage() {
        String output = RUN_COMMAND_HEADER + """
            failures:

            ---- json::r1095_crlf_empty_match stdout ----

            thread 'json::r1095_crlf_empty_match' (70547679) panicked at tests/util.rs:418:13:


            ==========
            command failed but expected success!
            stderr:
            thread '<unnamed>' (70547740) panicked at crates\\printer\\src\\json.rs:930:26:
            range start index 6 out of range for slice of length 1
            note: run with `RUST_BACKTRACE=1` environment variable to display a backtrace

            ---- legacy::old_format stdout ----
            thread 'legacy::old_format' panicked at 'assertion failed: left == right', src/lib.rs:5:9

            failures:
                json::r1095_crlf_empty_match

            test result: FAILED. 9 passed; 2 failed; 0 ignored
            """;

        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extract(null, "cargo test --workspace → exit 101", output);

        assertEquals(List.of(
            new TestFailureDetail("cargo-test", "json::r1095_crlf_empty_match", "tests/util.rs", 418,
                "command failed but expected success!"),
            new TestFailureDetail("cargo-test", "json::r1095_crlf_empty_match", "crates/printer/src/json.rs", 930,
                "range start index 6 out of range for slice of length 1"),
            new TestFailureDetail("cargo-test", "legacy::old_format", "src/lib.rs", 5,
                "assertion failed: left == right")),
            digest.failures());
        assertTrue(digest.formatted().contains("category=CODE_REGRESSION"), digest.formatted());
    }

    @Test
    void fallbackSkipsGenericRunCommandFailureHeader() {
        String output = RUN_COMMAND_HEADER + "error: failed to run custom build command for `openssl-sys`\n";

        VerificationFailureExtractor.FailureDigest digest =
            VerificationFailureExtractor.extract(null, CARGO_SUMMARY, output);

        assertEquals(1, digest.failures().size());
        assertEquals("error: failed to run custom build command for `openssl-sys`", digest.failures().get(0).message());
    }
}
