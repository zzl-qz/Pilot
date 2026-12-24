package com.pilot.server.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.nativebridge.PilotNativeSearch;
import com.pilot.core.workspace.AgentScope;
import com.pilot.core.workspace.PathValidator;

class PreFlightLocatorTest {
    @TempDir
    Path workspace;

    @Test
    void stackFrameKeepsLineAndPackageAheadOfSameNameAndNoisyReferences() throws Exception {
        String source = "src/main/java/example/billing/Client.java";
        Files.createDirectories(workspace.resolve("src/main/java/example/billing"));
        Files.createDirectories(workspace.resolve("src/main/java/example/auth"));
        Files.createDirectories(workspace.resolve("src/test/java/example/billing"));
        Files.writeString(workspace.resolve(source), "package example.billing;\nclass Client {}\n");
        Files.writeString(workspace.resolve("Client.java"), "class Client {}\n");
        Files.writeString(workspace.resolve("src/main/java/example/auth/Client.java"), "class Client {}\n");
        Files.writeString(workspace.resolve("src/test/java/example/billing/Client.java"),
            "// RetryException HandshakeFailure BillingFailure\n");
        var result = new PreFlightLocator(false, 300, 500, 6).locate(workspace, new PathValidator(workspace),
            "RetryException HandshakeFailure BillingFailure\n at example.billing.Client.send(Client.java:42)",
            Set.of());
        assertEquals(source, result.candidates().getFirst().displayPath(), result.candidates().toString());
        assertTrue(result.candidates().getFirst().reason().contains("L42"), result.renderBlock());
    }

    @Test
    void directlyNamedPathsKeepSourceLineAndExcludeUnrelatedHits() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.writeString(workspace.resolve("src/Form.tsx"), "const title = 'Form';");
        Files.writeString(workspace.resolve("src/Other.tsx"), "// VerifyTitle ViewModel MissingField");
        var locator = new PreFlightLocator(false, 300, 500, 6);
        for (String target : List.of("src\\Form.tsx:27:3", "src/Form.tsx#L27", "`src/Form.tsx:27`")) {
            var result = locator.locate(workspace, new PathValidator(workspace),
                "检查 " + target + " VerifyTitle ViewModel MissingField", Set.of());
            assertEquals("src/Form.tsx", result.candidates().getFirst().displayPath(), result.candidates().toString());
            assertTrue(result.candidates().getFirst().reason().contains("L27"), result.renderBlock());
        }
    }

    @Test
    void followsChineseButtonLabelsThroughTranslationKeysToImplementationAndTest() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        Files.createDirectories(workspace.resolve("locales"));
        Files.writeString(workspace.resolve("locales/zh-CN.json"), "{\n  \"form.submit\": \"提交\"\n}\n");
        Files.writeString(workspace.resolve("src/Form.tsx"), "const label = t('form.submit');");
        Files.writeString(workspace.resolve("src/Form.test.tsx"), "expect(button.title).toBe(t('form.submit'));");
        Files.writeString(workspace.resolve("src/Other.tsx"), "const label = t('comment.submit');");
        var paths = new PathValidator(workspace);
        for (var locator : List.of(new PreFlightLocator(), new PreFlightLocator(false, 300, 500, 6))) {
            for (String goal : List.of("点提交后转圈不消失", "点击“提交”按钮后卡住")) {
                var result = locator.locate(workspace, paths, goal, Set.of());
                assertTrue(result.candidatePaths().containsAll(
                    List.of("locales/zh-CN.json", "src/Form.tsx", "src/Form.test.tsx")), result.renderBlock());
                assertFalse(result.candidatePaths().contains("src/Other.tsx"));
                assertTrue(result.renderBlock().contains("form.submit"));
                var restricted = locator.locate(workspace, paths, goal, Set.of("locales/zh-CN.json"));
                assertFalse(restricted.hasCandidates(), "不应沿已排除文件继续检索");
            }
        }
    }

    @Test
    void visibleChineseErrorIsUsefulWithoutAnIdentifierButVagueProseIsNot() throws Exception {
        Files.writeString(workspace.resolve("ErrorBanner.vue"), "<p>账单重试已超上限</p>");
        var locator = new PreFlightLocator(false, 300, 500, 6);
        var paths = new PathValidator(workspace);
        var error = locator.locate(workspace, paths, "页面提示“账单重试已超上限”，怎么处理？", Set.of());
        assertEquals(Set.of("ErrorBanner.vue"), error.candidatePaths());
        assertFalse(locator.locate(workspace, paths, "帮我看看这个项目", Set.of()).hasCandidates());
    }

    @Test
    void locatesHighConfidencePathIdentifierAndLiteralInBothRipgrepAndFallback() throws Exception {
        Files.createDirectories(workspace.resolve("src/billing"));
        Files.createDirectories(workspace.resolve("src/auth"));
        Files.writeString(workspace.resolve("src/billing/InvoiceRetryScheduler.java"), """
            package billing;
            public class InvoiceRetryScheduler {
                public static final int MAX_RETRY_BACKOFF = 30;
                void schedule() { String msg = "账单重试已超上限"; }
            }
            """);
        Files.writeString(workspace.resolve("src/auth/LoginController.java"), """
            package auth;
            public class LoginController {
                String endpoint = "/api/v2/sessions/revoke";
            }
            """);

        PathValidator validator = new PathValidator(workspace);
        String prompt =
            "排查 InvoiceRetryScheduler 里 `MAX_RETRY_BACKOFF` 触发 \"账单重试已超上限\" 的问题，顺便核对 src\\auth\\LoginController.java";

        for (PreFlightLocator locator : List.of(new PreFlightLocator(), new PreFlightLocator(false, 300, 500, 6))) {
            PreFlightLocator.Result result = locator.locate(workspace, validator, prompt, Set.of());
            assertTrue(result.hasCandidates(), "应命中高置信候选");
            assertTrue(result.candidatePaths().contains("src/billing/InvoiceRetryScheduler.java"),
                result.candidates().toString());
            assertTrue(result.candidatePaths().contains("src/auth/LoginController.java"),
                result.candidates().toString());
            String block = result.renderBlock();
            assertTrue(block.startsWith("<candidate-targets status=\"unverified-hypothesis\">"), block);
            assertTrue(block.length() <= PreFlightLocator.MAX_RENDER_CHARS, "渲染长度不得超上限");
        }
    }

    @Test
    void skipsTrivialPromptsAndDiscardsOverlyGenericAnchors() throws Exception {
        Files.createDirectories(workspace.resolve("src"));
        for (int i = 1; i <= 25; i++) {
            Files.writeString(workspace.resolve("src/File" + i + ".java"),
                "class File" + i + " { String tag = \"CommonMarkerToken\"; }\n");
        }
        PathValidator validator = new PathValidator(workspace);
        PreFlightLocator locator = new PreFlightLocator(false, 300, 500, 6);

        assertFalse(locator.locate(workspace, validator, "你好", Set.of()).hasCandidates());
        assertFalse(locator.locate(workspace, validator, "继续", Set.of()).hasCandidates());
        assertFalse(locator.locate(workspace, validator, "帮我整体看看这个项目有什么可以改进的", Set.of()).hasCandidates());

        // 命中 25 个文件 (> 20) 的泛词必须被丢弃，不能注入低质量猜测
        PreFlightLocator.Result generic = locator.locate(workspace, validator, "检查一下 CommonMarkerToken 的用法", Set.of());
        assertFalse(generic.hasCandidates(), "命中超过 20 个文件的泛词应丢弃: " + generic.candidates());
    }

    @Test
    void excludesSensitiveFilesOutOfScopePathsAndAlreadyExcludedFiles() throws Exception {
        Files.createDirectories(workspace.resolve("src/public"));
        Files.createDirectories(workspace.resolve("src/private"));
        Files.writeString(workspace.resolve(".env"), "SPECIAL_SECRET_KEY=123\n");
        Files.writeString(workspace.resolve("src/private/HiddenSecretToken.java"), "class HiddenSecretToken {}\n");
        Files.writeString(workspace.resolve("src/public/VisibleTargetToken.java"), "class VisibleTargetToken {}\n");

        AgentScope scoped = AgentScope.readOnly(List.of("src/public/**"), List.of());
        PathValidator validator = new PathValidator(workspace, scoped);
        PreFlightLocator locator = new PreFlightLocator(false, 300, 500, 6);

        PreFlightLocator.Result result = locator.locate(workspace, validator,
            "查 SPECIAL_SECRET_KEY、HiddenSecretToken、VisibleTargetToken 与 .env", Set.of());
        assertTrue(result.candidatePaths().contains("src/public/VisibleTargetToken.java"));
        assertFalse(result.candidatePaths().contains(".env"));
        assertFalse(result.candidatePaths().contains("src/private/HiddenSecretToken.java"));

        // excludePaths 生效（用于 P2 计划推进排除已读/已改文件）
        PreFlightLocator.Result excluded =
            locator.locate(workspace, validator, "查 VisibleTargetToken", Set.of("src/public/VisibleTargetToken.java"));
        assertFalse(excluded.hasCandidates());
    }

    @Test
    void locatesRealPilotRepositoryTargetsQuicklyAndAccurately() {
        Path repoRoot = Path.of("").toAbsolutePath().normalize();
        if (!Files.isDirectory(repoRoot.resolve("pilot-core")) && repoRoot.getParent() != null
            && Files.isDirectory(repoRoot.getParent().resolve("pilot-core"))) {
            repoRoot = repoRoot.getParent();
        }
        if (!Files.isDirectory(repoRoot.resolve("pilot-core"))) {
            return;
        }
        PreFlightLocator locator = new PreFlightLocator();
        PreFlightLocator.Result result = locator.locate(repoRoot, new PathValidator(repoRoot),
            "优化 ReadTracker 的区间去重和 GoalExecutionPolicy 的 investigationGuidance 逻辑", Set.of());

        assertTrue(result.hasCandidates(), "在真实 Pilot 仓库应能命中目标文件");
        assertTrue(result.candidatePaths().stream().anyMatch(p -> p.endsWith("ReadTracker.java")),
            result.candidates().toString());
        assertTrue(result.candidatePaths().stream().anyMatch(p -> p.endsWith("GoalExecutionPolicy.java")),
            result.candidates().toString());
        assertTrue(result.elapsedMs() <= 500L, "真实仓库预定位耗时应在 500ms 内，实际: " + result.elapsedMs() + "ms");
    }

    @Test
    void exactStemDefinitionOutranksMultipleTestReferences() throws Exception {
        Files.createDirectories(workspace.resolve("src/main/java/demo"));
        Files.createDirectories(workspace.resolve("src/test/java/demo"));
        Files.writeString(workspace.resolve("src/main/java/demo/ReadTracker.java"), "public class ReadTracker {}\n");
        Files.writeString(workspace.resolve("src/main/java/demo/ReadFileTool.java"),
            "public class ReadFileTool { static final int DEFAULT_LINES = 200; ReadTracker tracker; }\n");
        for (int i = 1; i <= 7; i++) {
            Files.writeString(workspace.resolve("src/test/java/demo/Caller" + i + "Test.java"),
                "class Caller" + i + "Test { ReadFileTool tool; ReadTracker tracker; }\n");
        }
        PreFlightLocator locator = new PreFlightLocator(false, 300, 500, 6);
        PreFlightLocator.Result result = locator.locate(workspace, new PathValidator(workspace),
            "修复 ReadTracker 的区间覆盖和 ReadFileTool 的 DEFAULT_LINES", Set.of());

        assertTrue(result.candidatePaths().contains("src/main/java/demo/ReadTracker.java"),
            "类型定义文件 ReadTracker.java 不应被多个引用两者的测试文件挤出前 6 名: " + result.candidates());
        assertTrue(result.candidatePaths().contains("src/main/java/demo/ReadFileTool.java"),
            result.candidates().toString());
    }

    @Test
    void prioritizesPathsAndIdentifiersOverLiteralsAndFiltersCliNoise() throws Exception {
        Files.createDirectories(workspace.resolve("src/main/java/demo"));
        Files.createDirectories(workspace.resolve("src/test/java/demo"));
        Files.writeString(workspace.resolve("src/main/java/demo/MeteredModelClient.java"),
            "public class MeteredModelClient {}\n");
        Files.writeString(workspace.resolve("src/main/java/demo/UsageService.java"), "public class UsageService {}\n");
        Files.writeString(workspace.resolve("src/test/java/demo/RunCommandNoiseTest.java"),
            "class RunCommandNoiseTest { String a = \"git commit\"; String b = \"spotless:check\"; String c = \"checkstyle:check\"; String d = \"quality-gate\"; }\n");

        PreFlightLocator locator = new PreFlightLocator(false, 300, 500, 6);
        String prompt = "重构 MeteredModelClient 和 UsageService，消除 `high-cyclomatic-complexity` 与 `long-method`，"
            + "要求跑过 `./mvnw test`、`spotless:check`、`checkstyle:check` 与 `quality-gate`，严禁执行 `git commit` 和 `git push`，"
            + "同时注意 \"第一条普通中文提示\"、\"第二条普通中文提示\"、\"第三条普通中文提示\"、\"第四条普通中文提示\"、"
            + "\"第五条普通中文提示\"、\"第六条普通中文提示\"、\"第七条普通中文提示\"、\"第八条普通中文提示\"。";

        PreFlightLocator.Result result = locator.locate(workspace, new PathValidator(workspace), prompt, Set.of());
        assertTrue(result.candidatePaths().contains("src/main/java/demo/MeteredModelClient.java"),
            "高优先级标识符不应被普通字面量挤出 MAX_ANCHORS: " + result.candidates());
        assertTrue(result.candidatePaths().contains("src/main/java/demo/UsageService.java"),
            result.candidates().toString());
        assertFalse(result.candidatePaths().contains("src/test/java/demo/RunCommandNoiseTest.java"),
            "CLI/构建/质量门禁命令字面量不应污染候选列表: " + result.candidates());
    }

    @Test
    void ignoresBinaryArtifactsAndFrameworkStopWordsInAnchors() throws Exception {
        Files.createDirectories(workspace.resolve("scripts"));
        Files.writeString(workspace.resolve("scripts/smoke.mjs"),
            "// pilot-server-0.0.1-SNAPSHOT.jar and TypeScript Playwright check\n");
        PreFlightLocator locator = new PreFlightLocator(false, 300, 500, 6);
        PreFlightLocator.Result result = locator.locate(workspace, new PathValidator(workspace),
            "排查 pilot-server-0.0.1-SNAPSHOT.jar 启动时 TypeScript 与 Playwright 报错", Set.of());
        assertFalse(result.candidatePaths().contains("scripts/smoke.mjs"),
            "jar 构建产物和通用框架名不应把无关脚本推入候选: " + result.candidates());
    }

    @Test
    void adversarialInputsDoNotTriggerReDoSOrStackOverflow() {
        String hugeUpperRun = "Aa" + "A".repeat(12_000) + "-";
        String deepPath = "a" + "/b".repeat(6_000) + ".java";
        String deepRoute = "/api" + "/seg".repeat(6_000);
        String hugeChinese = "全公司客户查重公域邮箱社媒账号".repeat(1_500);
        Assertions.assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            PreFlightLocator.extractAnchors(hugeUpperRun);
            PreFlightLocator.extractAnchors(deepPath);
            PreFlightLocator.extractAnchors(deepRoute);
            PreFlightLocator.extractAnchors(hugeChinese);
        });
    }

    @Test
    void locatesVagueChineseEnterprisePromptWithinBudgetAcrossNativeAndFallback() throws Exception {
        Path servicePath = workspace.resolve("src/main/java/com/crm/customer/CustomerDuplicateSearchService.java");
        Path mapperPath = workspace.resolve("src/main/resources/mapper/CustomerDuplicateSearchMapper.xml");
        Path distractionPath = workspace.resolve("src/main/java/com/crm/other/AuditLogNote.java");
        Files.createDirectories(servicePath.getParent());
        Files.createDirectories(mapperPath.getParent());
        Files.createDirectories(distractionPath.getParent());
        Files.writeString(servicePath, """
            package com.crm.customer;
            /**
             * 全公司客户查重服务：过滤公域邮箱并支持社交账号检索
             */
            @Tag(name = "客户查重")
            public class CustomerDuplicateSearchService {
                void search() {
                    // 忽略公域邮箱，检索社交账号
                }
            }
            """);
        Files.writeString(mapperPath, """
            <?xml version="1.0" encoding="UTF-8" ?>
            <mapper namespace="com.crm.customer.CustomerDuplicateSearchMapper">
                <!-- 全公司客户查重：排除公域邮箱，支持社媒账号检索 -->
                <select id="searchDuplicates">SELECT id FROM crm_customer</select>
            </mapper>
            """);
        Files.writeString(distractionPath, """
            package com.crm.other;
            class AuditLogNote {
                void note() {
                    // 客户查重日志占位
                }
            }
            """);

        String prompt = "销售团队反馈全公司客户查重功能有问题，公域邮箱会误匹配，社媒账号搜不到";
        PathValidator validator = new PathValidator(workspace);
        for (PreFlightLocator locator : List.of(new PreFlightLocator(), new PreFlightLocator(false, 120, 150, 6))) {
            PreFlightLocator.Result result = locator.locate(workspace, validator, prompt, Set.of());
            assertTrue(result.hasCandidates(), "模糊中文企业需求应命中高置信候选: " + result);
            assertTrue(
                result.candidatePaths().contains("src/main/java/com/crm/customer/CustomerDuplicateSearchService.java"),
                result.candidates().toString());
            assertTrue(result.candidatePaths().contains("src/main/resources/mapper/CustomerDuplicateSearchMapper.xml"),
                result.candidates().toString());
            assertFalse(result.candidatePaths().contains("src/main/java/com/crm/other/AuditLogNote.java"),
                "单处非结构化提及的干扰文件不应进入候选: " + result.candidates());
            assertTrue(result.elapsedMs() <= 150L, "中文预定位耗时应控制在 150ms 内，实际: " + result.elapsedMs() + "ms");
            assertTrue(result.renderBlock().startsWith("<candidate-targets status=\"unverified-hypothesis\">"),
                result.renderBlock());
        }
    }

    @Test
    void abstainsWithLowConfidenceOnNoisyOrDiffuseChinesePrompts() throws Exception {
        Path srcDir = Files.createDirectories(workspace.resolve("src/main/java/demo"));
        // 1. 单文件仅普通注释命中单语义组（含子词“查重”也不得伪造双词共现）
        Files.writeString(srcDir.resolve("SingleNote.java"), "class SingleNote { /* 普通说明 */ String s = \"客户查重\"; }\n");
        PathValidator validator = new PathValidator(workspace);
        PreFlightLocator locator = new PreFlightLocator(false, 120, 150, 6);

        PreFlightLocator.Result vague = locator.locate(workspace, validator, "销售团队反馈这个模块整体有点问题，帮我排查一下", Set.of());
        assertFalse(vague.hasCandidates(), "无具体领域词的泛化中文提问不应注入候选: " + vague);

        PreFlightLocator.Result singleWeak = locator.locate(workspace, validator, "帮忙看下全公司客户查重情况", Set.of());
        assertFalse(singleWeak.hasCandidates(), "单个非结构化领域词（含其子词）不得伪造共现突破门禁: " + singleWeak);
        assertEquals("low_confidence", singleWeak.skipReason());

        // 2. 弥散命中：12 个文件以完全相同得分命中同一组词，集中度边际不足 (< 1.2x) 必须弃权
        Path diffuseDir = Files.createDirectories(workspace.resolve("src/main/java/diffuse"));
        for (int i = 1; i <= 12; i++) {
            Files.writeString(diffuseDir.resolve("Module" + i + ".java"),
                "class Module" + i + " { String a = \"渠道对账\"; String b = \"分润结算\"; }\n");
        }
        PreFlightLocator.Result diffuse = locator.locate(workspace, validator, "排查渠道对账与分润结算逻辑", Set.of());
        assertFalse(diffuse.hasCandidates(), "多文件均摊命中的弥散结果必须弃权: " + diffuse);
        assertEquals("low_confidence", diffuse.skipReason());
    }

    @Test
    void filtersHighFrequencyChineseDomainTermWithoutTruncationCliff() throws Exception {
        Path noiseDir = Files.createDirectories(workspace.resolve("src/main/java/noise"));
        for (int i = 1; i <= 35; i++) {
            StringBuilder body = new StringBuilder("class Noise" + i + " {\n");
            for (int line = 0; line < 45; line++) {
                body.append("    String k").append(line).append(" = \"批量导出\";\n");
            }
            body.append("}\n");
            Files.writeString(noiseDir.resolve("Noise" + i + ".java"), body.toString());
        }
        Path targetService = workspace.resolve("src/main/java/com/fin/InvoiceRedFlushService.java");
        Path targetMapper = workspace.resolve("src/main/resources/mapper/InvoiceRedFlushMapper.xml");
        Files.createDirectories(targetService.getParent());
        Files.createDirectories(targetMapper.getParent());
        Files.writeString(targetService, """
            package com.fin;
            /**
             * 红字发票冲红服务：校验冲红税额
             */
            @Tag(name = "红字发票")
            public class InvoiceRedFlushService {
                void flush() { // 批量导出后执行红字发票冲红
                }
            }
            """);
        Files.writeString(targetMapper, """
            <mapper namespace="com.fin.InvoiceRedFlushMapper">
                <!-- 红字发票冲红 SQL -->
                <select id="selectRedInvoice">SELECT 1</select>
            </mapper>
            """);

        PathValidator validator = new PathValidator(workspace);
        String prompt = "财务同事反馈批量导出之后，红字发票冲红税额对不上";
        for (PreFlightLocator locator : List.of(new PreFlightLocator(), new PreFlightLocator(false, 120, 150, 6))) {
            PreFlightLocator.Result result = locator.locate(workspace, validator, prompt, Set.of());
            assertTrue(result.hasCandidates(), "高频词应被 Stage1 过滤而不拖垮低频领域词命中: " + result);
            assertTrue(result.candidatePaths().contains("src/main/java/com/fin/InvoiceRedFlushService.java"),
                result.candidates().toString());
            assertTrue(result.candidatePaths().contains("src/main/resources/mapper/InvoiceRedFlushMapper.xml"),
                result.candidates().toString());
            assertTrue(result.candidatePaths().stream().noneMatch(p -> p.startsWith("src/main/java/noise/")),
                "df > 30 的高频噪声文件不得混入候选: " + result.candidates());
            assertTrue(result.elapsedMs() <= 150L, "高频词过滤不应触发截断回退超时，实际: " + result.elapsedMs() + "ms");
        }
    }

    @Test
    void rareStructuralChineseHitPassesWhileNonRareStructuralAbstains() throws Exception {
        Path dir = Files.createDirectories(workspace.resolve("src/main/java/customs"));
        Files.writeString(dir.resolve("CustomsClearanceController.java"), """
            package customs;
            class CustomsClearanceController {
                @Operation(summary = "跨境清关")
                void submit() {}
            }
            """);
        Path commonDir = Files.createDirectories(workspace.resolve("src/main/java/common"));
        for (int i = 1; i <= 7; i++) {
            Files.writeString(commonDir.resolve("Approval" + i + "Controller.java"),
                "class Approval" + i + "Controller { @Operation(summary = \"通用审批\") void run() {} }\n");
        }

        PathValidator validator = new PathValidator(workspace);
        PreFlightLocator locator = new PreFlightLocator(false, 120, 150, 6);

        PreFlightLocator.Result rareHit = locator.locate(workspace, validator, "排查跨境清关逻辑", Set.of());
        assertEquals(Set.of("src/main/java/customs/CustomsClearanceController.java"), rareHit.candidatePaths(),
            "df <= 5 的结构化注解单锚点应通过门禁");

        PreFlightLocator.Result nonRareHit = locator.locate(workspace, validator, "排查通用审批逻辑", Set.of());
        assertFalse(nonRareHit.hasCandidates(), "df > 5 的单领域词即使在注解行也应弃权: " + nonRareHit);
        assertEquals("low_confidence", nonRareHit.skipReason());
    }

    @Test
    void directoryCooccurrenceBoostsSiblingModuleFiles() throws Exception {
        Path pkg = Files.createDirectories(workspace.resolve("src/main/java/com/crm/dup"));
        Files.writeString(pkg.resolve("DupCheckService.java"), """
            package com.crm.dup;
            @Tag(name = "客户查重")
            public class DupCheckService {
                /** 过滤公域邮箱 */
                void filter() {}
            }
            """);
        // 制造 6 个命中“社媒账号”的注解文件，使 df = 6 (> 5)，单结构化命中仅 49 分 (< 50)，
        // 仅当与同目录 DupCheckService 触发目录共现 (+8 -> 57) 时才晋级候选
        Files.writeString(pkg.resolve("DupSocialHelper.java"), """
            package com.crm.dup;
            public class DupSocialHelper {
                @Schema(description = "社媒账号")
                String handle;
            }
            """);
        Path other = Files.createDirectories(workspace.resolve("src/main/java/com/other"));
        for (int i = 1; i <= 5; i++) {
            Files.writeString(other.resolve("OtherSocial" + i + ".java"),
                "class OtherSocial" + i + " { @Schema(description = \"社媒账号\") String h; }\n");
        }

        PreFlightLocator locator = new PreFlightLocator(false, 120, 150, 6);
        PreFlightLocator.Result result =
            locator.locate(workspace, new PathValidator(workspace), "排查全公司客户查重、公域邮箱与社媒账号逻辑", Set.of());
        assertTrue(result.candidatePaths().contains("src/main/java/com/crm/dup/DupCheckService.java"),
            result.candidates().toString());
        assertTrue(result.candidatePaths().contains("src/main/java/com/crm/dup/DupSocialHelper.java"),
            "同目录共现 (+8) 应将同包协作文件提拔进候选: " + result.candidates());
        assertTrue(result.candidatePaths().stream().noneMatch(p -> p.startsWith("src/main/java/com/other/")),
            "异目录非稀缺单命中文件不应被提拔: " + result.candidates());
    }

    @Test
    void locatesLongChineseBackendPromptPastConversationalPreamble() throws Exception {
        Path servicePath = workspace.resolve("src/main/java/com/crm/visit/VisitReceptionService.java");
        Path mapperPath = workspace.resolve("src/main/resources/mapper/VisitReceptionMapper.xml");
        Path noisePath = workspace.resolve("src/main/java/com/crm/common/SecurityAuditNote.java");
        Files.createDirectories(servicePath.getParent());
        Files.createDirectories(mapperPath.getParent());
        Files.createDirectories(noisePath.getParent());
        Files.writeString(servicePath, """
            package com.crm.visit;
            /**
             * 拜访接待服务：控制联系方式脱敏与接待来宾婉拒状态下的可见性
             */
            @Tag(name = "拜访接待")
            public class VisitReceptionService {
                void maskContact() {
                    // 接待来宾被婉拒后隐藏联系方式并执行脱敏
                }
            }
            """);
        Files.writeString(mapperPath, """
            <?xml version="1.0" encoding="UTF-8" ?>
            <mapper namespace="com.crm.visit.VisitReceptionMapper">
                <!-- 拜访接待列表查询：联系方式脱敏、接待来宾婉拒过滤 -->
                <select id="selectVisitReceptions">SELECT id FROM crm_visit_reception</select>
            </mapper>
            """);
        Files.writeString(noisePath, """
            package com.crm.common;
            class SecurityAuditNote {
                void note() {
                    // 客户资料巡检记录
                }
            }
            """);

        String prompt =
            "我们销售和接待这块客户资料有两个安全权限漏洞帮我全修好：" + "1. 拜访接待里联系方式脱敏没有生效，列表中依然能看到完整号码；" + "2. 接待来宾被婉拒后，销售还能查看对方联系方式和拜访接待详情。";
        PathValidator validator = new PathValidator(workspace);
        for (PreFlightLocator locator : List.of(new PreFlightLocator(), new PreFlightLocator(false, 250, 350, 6))) {
            PreFlightLocator.Result result = locator.locate(workspace, validator, prompt, Set.of());
            assertTrue(result.hasCandidates(), "长口语开场中文后端需求应命中目标文件: " + result);
            assertTrue(result.candidatePaths().contains("src/main/java/com/crm/visit/VisitReceptionService.java"),
                result.candidates().toString());
            assertTrue(result.candidatePaths().contains("src/main/resources/mapper/VisitReceptionMapper.xml"),
                result.candidates().toString());
            assertFalse(result.candidatePaths().contains("src/main/java/com/crm/common/SecurityAuditNote.java"),
                "仅被开场白弱提及的无关文件不应进入候选: " + result.candidates());
        }
    }

    @Test
    void locatesFrontendFilesFromRareQuotedChineseUiLiteralsWithoutAsciiSymbols() throws Exception {
        Path drawerPath = workspace.resolve("src/pages/mail/MailComposeDrawer.tsx");
        Path guardPath = workspace.resolve("src/pages/mail/useMailComposeCloseGuard.tsx");
        Path docNoise = workspace.resolve("docs/mail-faq.md");
        Files.createDirectories(drawerPath.getParent());
        Files.createDirectories(docNoise.getParent());
        Files.writeString(drawerPath, """
            export function MailComposeDrawer() {
              const notify = () => {
                message.success('邮件已发送');
              };
              return <div />;
            }
            """);
        Files.writeString(guardPath, """
            export function useMailComposeCloseGuard() {
              const tip = '关闭窗口不会取消发送任务';
              return { tip };
            }
            """);
        Files.writeString(docNoise, "说明文档仅提及“仅在文档出现的稀缺文案”用于排障参考。\n");

        PathValidator validator = new PathValidator(workspace);
        String frontendPrompt = "写信抽屉点发送后马上提示“邮件已发送”，如果这时候关闭抽屉还会弹出“关闭窗口不会取消发送任务”，帮我核对这两个交互时机是否一致。";
        for (PreFlightLocator locator : List.of(new PreFlightLocator(), new PreFlightLocator(false, 250, 350, 6))) {
            PreFlightLocator.Result result = locator.locate(workspace, validator, frontendPrompt, Set.of());
            assertTrue(result.hasCandidates(), "稀缺引号中文 UI 文案应通过强锚点门禁: " + result);
            assertTrue(result.candidatePaths().contains("src/pages/mail/MailComposeDrawer.tsx"),
                result.candidates().toString());
            assertTrue(result.candidatePaths().contains("src/pages/mail/useMailComposeCloseGuard.tsx"),
                result.candidates().toString());
        }

        // 仅命中文档（docs/*.md）的稀缺引号字面量不得绕过纯语义门禁注入文档噪声
        PreFlightLocator fallback = new PreFlightLocator(false, 250, 350, 6);
        PreFlightLocator.Result docOnly = fallback.locate(workspace, validator, "帮我看一下“仅在文档出现的稀缺文案”这段说明", Set.of());
        assertFalse(docOnly.hasCandidates(), "仅命中文档的字面量不应绕过门禁: " + docOnly);
        assertEquals(PreFlightLocator.SKIP_LOW_CONFIDENCE, docOnly.skipReason());
    }

    @Test
    void abstainsOnGenericNoisyArchitectureAndPerformanceChinesePrompt() throws Exception {
        Path srcDir = Files.createDirectories(workspace.resolve("src/main/java/app"));
        Files.writeString(srcDir.resolve("Bootstrap.java"),
            "public class Bootstrap { /* 整体代码逻辑、架构和性能说明 */ void run() {} }\n");

        PathValidator validator = new PathValidator(workspace);
        String genericPrompt = "帮我看一下整体代码逻辑有没有什么问题，顺便检查一下架构和性能";
        for (PreFlightLocator locator : List.of(new PreFlightLocator(), new PreFlightLocator(false, 250, 350, 6))) {
            PreFlightLocator.Result result = locator.locate(workspace, validator, genericPrompt, Set.of());
            assertFalse(result.hasCandidates(), "纯泛化工程提问必须零候选弃权: " + result);
            assertEquals(PreFlightLocator.SKIP_NO_ANCHORS, result.skipReason());
        }
    }

    @Test
    void parallelStage1NativeSearchIsBoundedAndDeterministic() throws Exception {
        List<String> targets = writeParallelOrderFixture();
        String alphaRel = targets.get(0);
        String betaRel = targets.get(1);
        PathValidator validator = new PathValidator(workspace);
        String prompt = "1. 订单清分与税率核算；2. 跨境核销；3. 退款对账；4. 分账打款；5. 滞纳金减免";

        AtomicInteger inFlight = new AtomicInteger(0);
        AtomicInteger maxInFlight = new AtomicInteger(0);
        PreFlightLocator parallelLocator = new PreFlightLocator(true, 400, 600, 6, spec -> {
            int active = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(active, Math::max);
            try {
                String pattern = spec.pattern();
                long delayMs = pattern.contains("订单清分") ? 45L : pattern.contains("退款对账") ? 5L : 20L;
                Thread.sleep(delayMs);
                if (pattern.contains("订单清分") || pattern.contains("税率核算") || pattern.contains("跨境核销")) {
                    return Optional.of(List.of(new PilotNativeSearch.FileCount(alphaRel, 1)));
                }
                if (pattern.contains("退款对账") || pattern.contains("分账打款") || pattern.contains("滞纳金减免")) {
                    return Optional.of(List.of(new PilotNativeSearch.FileCount(betaRel, 1)));
                }
                return Optional.of(List.of());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } finally {
                inFlight.decrementAndGet();
            }
        });
        PreFlightLocator.Result parallelResult = parallelLocator.locate(workspace, validator, prompt, Set.of());
        assertTrue(parallelResult.hasCandidates(), "并发 Stage1 应返回全部高置信候选: " + parallelResult);
        assertEquals(List.of(alphaRel, betaRel),
            parallelResult.candidates().stream().map(PreFlightLocator.Candidate::displayPath).toList(),
            "乱序完成时仍应保持确定性候选排序");
        assertTrue(maxInFlight.get() >= 2, "Stage1 应真实并发执行而非串行，实测并发峰值为 " + maxInFlight.get());
        assertTrue(maxInFlight.get() <= PreFlightLocator.STAGE1_NATIVE_CONCURRENCY,
            "Stage1 并发度不得超过有界上限 " + PreFlightLocator.STAGE1_NATIVE_CONCURRENCY + "，实测为 " + maxInFlight.get());
    }

    @Test
    void parallelStage1NativeSearchEnforcesTimeoutAndFallsBackOnUnavailable() throws Exception {
        List<String> targets = writeParallelOrderFixture();
        String alphaRel = targets.get(0);
        String betaRel = targets.get(1);
        PathValidator validator = new PathValidator(workspace);
        String prompt = "1. 订单清分与税率核算；2. 跨境核销；3. 退款对账；4. 分账打款；5. 滞纳金减免";

        // 1. 慢锚点超时安全：单个挂起 2s 的锚点不得阻塞定位，快速完成的锚点仍能正常产出候选并按预算返回
        PreFlightLocator stragglerLocator = new PreFlightLocator(true, 80, 200, 6, spec -> {
            try {
                if (spec.pattern().contains("滞纳金减免") || spec.pattern().contains("分账打款")) {
                    Thread.sleep(2_000L);
                    return Optional.of(List.of(new PilotNativeSearch.FileCount(betaRel, 1)));
                }
                if (spec.pattern().contains("订单清分") || spec.pattern().contains("税率核算")) {
                    return Optional.of(List.of(new PilotNativeSearch.FileCount(alphaRel, 1)));
                }
                return Optional.of(List.of());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        });
        long startedNs = System.nanoTime();
        PreFlightLocator.Result stragglerResult = stragglerLocator.locate(workspace, validator, prompt, Set.of());
        long wallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs);
        assertTrue(wallMs < 500L, "存在 2s 慢锚点时必须按预算及时返回，实际耗时 " + wallMs + "ms");
        assertTrue(stragglerResult.timedOut(), "存在被截断的慢锚点时应标记 timedOut=true");
        assertTrue(stragglerResult.candidatePaths().contains(alphaRel), "在预算内完成的快锚点仍应产出候选: " + stragglerResult);

        // 2. 全部原生调用不可用（Optional.empty）时，应优雅回退到纯 Java / grep 检索而非直接报错
        PreFlightLocator fallbackOnNativeFailure = new PreFlightLocator(true, 250, 350, 6, ignored -> Optional.empty());
        PreFlightLocator.Result recovered = fallbackOnNativeFailure.locate(workspace, validator, prompt, Set.of());
        assertTrue(recovered.candidatePaths().containsAll(List.of(alphaRel, betaRel)),
            "原生搜索失败时应无缝回退并找回目标文件: " + recovered);
    }

    @Test
    void runsRareQuotedLiteralsBeforeDomainTermsAndPreservesStage2HitsWhenSlowDomainTermTimesOut() throws Exception {
        assertEquals(900L, PreFlightLocator.DEFAULT_SOFT_BUDGET_MS);
        assertEquals(1_200L, PreFlightLocator.DEFAULT_HARD_BUDGET_MS);
        assertEquals(6, PreFlightLocator.STAGE1_NATIVE_CONCURRENCY);

        Path drawerPath = workspace.resolve("apps/crm_web/src/pages/mail/components/MailComposeDrawer.tsx");
        Path guardPath = workspace.resolve("apps/crm_web/src/pages/mail/hooks/useMailComposeCloseGuard.tsx");
        Files.createDirectories(drawerPath.getParent());
        Files.createDirectories(guardPath.getParent());
        Files.writeString(drawerPath, "export function MailComposeDrawer() { message.success('邮件已发送'); }\n");
        Files.writeString(guardPath,
            "export function useMailComposeCloseGuard() { const tip = '关闭窗口不会取消发送任务'; return tip; }\n");

        String prompt = "CRM 写信窗口提交后既不弹“邮件已发送”也不自动关闭，结束后点关闭还弹“关闭窗口不会取消发送任务”，顺便核对定时发送、草稿锁定与轮询状态。";
        List<String> executedPatterns = new CopyOnWriteArrayList<>();
        PreFlightLocator locator = new PreFlightLocator(true, 90, 350, 6, spec -> {
            String pattern = spec.pattern();
            executedPatterns.add(pattern);
            try {
                if (pattern.contains("关闭窗口不会取消发送任务")) {
                    return Optional.of(List.of(new PilotNativeSearch.FileCount(
                        "apps/crm_web/src/pages/mail/hooks/useMailComposeCloseGuard.tsx", 1)));
                }
                if (pattern.contains("邮件已发送")) {
                    return Optional.of(List.of(new PilotNativeSearch.FileCount(
                        "apps/crm_web/src/pages/mail/components/MailComposeDrawer.tsx", 1)));
                }
                // 模拟大仓高频/泛领域词在 Stage1 超过 softDeadline
                Thread.sleep(600L);
                return Optional.of(List.of());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        });

        PreFlightLocator.Result result = locator.locate(workspace, new PathValidator(workspace), prompt, Set.of());
        assertTrue(result.timedOut(), "慢领域词越过 softDeadline 时应记录 timedOut=true");
        assertEquals("", result.skipReason(), "已完成稀缺字面量命中不得因慢词超时被弃权: " + result);
        assertTrue(result.candidatePaths().contains("apps/crm_web/src/pages/mail/components/MailComposeDrawer.tsx"),
            "Stage2 必须保留 softDeadline 前完成的“邮件已发送”命中: " + result.candidates());
        assertTrue(result.candidatePaths().contains("apps/crm_web/src/pages/mail/hooks/useMailComposeCloseGuard.tsx"),
            "Stage2 必须保留 softDeadline 前完成的“关闭窗口不会取消发送任务”命中: " + result.candidates());
        assertTrue(executedPatterns.size() >= 2, executedPatterns.toString());
        List<String> extractedTexts = PreFlightLocator.extractAnchors(prompt).stream()
            .map(PreFlightModels.Anchor::getText).toList();
        int firstWaveSize = Math.min(PreFlightLocator.STAGE1_NATIVE_CONCURRENCY, extractedTexts.size());
        assertTrue(
            extractedTexts.subList(0, firstWaveSize).contains("关闭窗口不会取消发送任务")
                && extractedTexts.subList(0, firstWaveSize).contains("邮件已发送"),
            "稀缺引号 LITERAL 锚点必须排在首批并发 Stage1 派发队列前列: " + extractedTexts);
        assertTrue(
            executedPatterns.stream().anyMatch(p -> p.contains("关闭窗口不会取消发送任务"))
                && executedPatterns.stream().anyMatch(p -> p.contains("邮件已发送")),
            "两个稀缺引号 LITERAL 锚点均应进入 Stage1 原生检索执行: " + executedPatterns);
    }

    @Test
    void convergesMonorepoScopeDirExcludesSiblingDfAndRecallsHelperAndTargetedCheck() throws Exception {
        Files.writeString(workspace.resolve("pnpm-workspace.yaml"), "packages:\n  - 'apps/*'\n");
        Files.writeString(workspace.resolve("package.json"), "{\"name\":\"rst_frontend\"}\n");
        Path erpDir = Files.createDirectories(workspace.resolve("apps/cb_erp_web/src/mail"));
        Files.writeString(workspace.resolve("apps/cb_erp_web/package.json"), "{\"name\":\"cb_erp_web\"}\n");
        // 兄弟应用 apps/cb_erp_web 塞入 35 个命中“邮件模板”的文件（远超 30 的 DF 上限）
        for (int i = 1; i <= 35; i++) {
            Files.writeString(erpDir.resolve("ErpMail" + i + ".tsx"),
                "export function ErpMail" + i + "() { return <span>邮件模板</span>; }\n");
        }
        Path crmDir = Files.createDirectories(workspace.resolve("apps/crm_web/src/pages/mail"));
        Files.writeString(workspace.resolve("apps/crm_web/package.json"), """
            {
              "name": "crm_web",
              "scripts": {
                "check:convert-templates": "node scripts/check-convert-templates.cjs",
                "check:mail": "node scripts/check-mail.cjs"
              }
            }
            """);
        Files.writeString(crmDir.resolve("MailTemplateEditor.tsx"), """
            import { convertMailTemplate } from './mailTemplateHelper';
            export function MailTemplateEditor() {
              const title = <span>邮件模板</span>;
              return convertMailTemplate('转换规则');
            }
            """);
        Files.writeString(crmDir.resolve("mailTemplateHelper.ts"),
            "export function convertMailTemplate(rule: string) { return rule; }\n");

        PathValidator validator = new PathValidator(workspace);
        String prompt = "修改 crm_web 邮件模板转换规则逻辑并验证";

        // 1. 原生 Stage1 路径：搜索根必须收敛到 apps/crm_web，且即使返回兄弟应用 35 个文件也不计入 DF 上限并被降权
        List<Path> seenRoots = new CopyOnWriteArrayList<>();
        PreFlightLocator nativeScoped = new PreFlightLocator(true, 400, 600, 8, spec -> {
            seenRoots.add(spec.root());
            List<PilotNativeSearch.FileCount> files = new ArrayList<>();
            for (int i = 1; i <= 35; i++) {
                files.add(new PilotNativeSearch.FileCount("apps/cb_erp_web/src/mail/ErpMail" + i + ".tsx", 1));
            }
            files.add(new PilotNativeSearch.FileCount("src/pages/mail/MailTemplateEditor.tsx", 1));
            return Optional.of(files);
        });
        PreFlightLocator.Result nativeResult = nativeScoped.locate(workspace, validator, prompt, Set.of());
        assertTrue(nativeResult.hasCandidates(), "收敛作用域后兄弟应用噪声不得撑爆 DF 导致弃权: " + nativeResult);
        assertTrue(seenRoots.stream().allMatch(r -> r.endsWith(Path.of("apps", "crm_web"))),
            "Stage1 原生搜索根应直接收敛到 apps/crm_web: " + seenRoots);
        assertEquals("apps/crm_web/src/pages/mail/MailTemplateEditor.tsx",
            nativeResult.candidates().getFirst().displayPath(), nativeResult.candidates().toString());
        assertTrue(nativeResult.candidatePaths().contains("apps/crm_web/src/pages/mail/mailTemplateHelper.ts"),
            "剩余预算充足时应沿相对 import 召回同子应用公共 helper: " + nativeResult.candidates());
        assertTrue(nativeResult.renderBlock().contains("check:mail"), "渲染块应附带命中的定向检查脚本: " + nativeResult.renderBlock());

        // 2. Fallback 路径：同样锁定 apps/crm_web，绝不误推 apps/cb_erp_web
        PreFlightLocator fallbackScoped = new PreFlightLocator(false, 400, 600, 8);
        PreFlightLocator.Result fallbackResult = fallbackScoped.locate(workspace, validator, prompt, Set.of());
        assertTrue(fallbackResult.candidatePaths().contains("apps/crm_web/src/pages/mail/MailTemplateEditor.tsx"),
            fallbackResult.candidates().toString());
        assertTrue(fallbackResult.candidatePaths().contains("apps/crm_web/src/pages/mail/mailTemplateHelper.ts"),
            fallbackResult.candidates().toString());
        assertTrue(fallbackResult.candidatePaths().stream().noneMatch(p -> p.startsWith("apps/cb_erp_web/")),
            "锁定 apps/crm_web 时绝不应误推兄弟应用 apps/cb_erp_web: " + fallbackResult.candidates());
    }

    @Test
    void retainsChineseDomainTermsPastStrongAsciiThresholdHandlesMixedPhrasesAndAlignsLimits() throws Exception {
        assertEquals(8, PreFlightLocator.DEFAULT_MAX_CANDIDATES);
        assertEquals(1_600, PreFlightLocator.MAX_RENDER_CHARS);

        Files.createDirectories(workspace.resolve("src/export"));
        Files.writeString(workspace.resolve("src/export/PdfExportService.ts"), """
            export class PdfExportService {
              // PDF导出 与 mail模板 渲染引擎
              render() { return 'PDF导出'; }
            }
            """);

        // 含 3 个强 ASCII 标识符时，仍保留 Top 3 高分中文领域词与中英混合短语（PDF导出 / mail模板）
        String mixedPrompt = "调整 AlphaAdapter、BravoGateway、CharlieMapper 里的 PDF导出 和 mail模板 以及 红字发票 逻辑";
        List<String> executedPatterns = new CopyOnWriteArrayList<>();
        PreFlightLocator locator = new PreFlightLocator(true, 300, 500, 8, spec -> {
            executedPatterns.add(spec.pattern());
            if (spec.pattern().contains("PDF导出") || spec.pattern().contains("mail模板")) {
                return Optional.of(List.of(new PilotNativeSearch.FileCount("src/export/PdfExportService.ts", 1)));
            }
            return Optional.of(List.of());
        });
        PreFlightLocator.Result result = locator.locate(workspace, new PathValidator(workspace), mixedPrompt, Set.of());
        assertTrue(result.candidatePaths().contains("src/export/PdfExportService.ts"),
            "strongAsciiCount >= 3 时中英混合短语与中文领域词仍应参与 Stage1 定位: " + result.candidates());
        assertTrue(executedPatterns.stream().anyMatch(p -> p.contains("PDF导出")), executedPatterns.toString());
        assertTrue(executedPatterns.stream().anyMatch(p -> p.contains("mail模板")), executedPatterns.toString());
        assertTrue(executedPatterns.stream().anyMatch(p -> p.contains("红字发票")), executedPatterns.toString());
        assertTrue(executedPatterns.size() <= PreFlightLocator.MAX_ANCHORS, executedPatterns.toString());
    }

    private List<String> writeParallelOrderFixture() throws Exception {
        Files.createDirectories(workspace.resolve("src/main/java/com/order"));
        String alphaRel = "src/main/java/com/order/AlphaSettlementService.java";
        String betaRel = "src/main/java/com/order/BetaReconcileService.java";
        Files.writeString(workspace.resolve(alphaRel), """
            package com.order;
            /** 订单清分与税率核算服务 */
            public class AlphaSettlementService {
                void settle() { String a = "订单清分"; String b = "税率核算"; String c = "跨境核销"; }
            }
            """);
        Files.writeString(workspace.resolve(betaRel), """
            package com.order;
            /** 退款对账与分账打款服务 */
            public class BetaReconcileService {
                void reconcile() { String a = "退款对账"; String b = "分账打款"; String c = "滞纳金减免"; }
            }
            """);
        return List.of(alphaRel, betaRel);
    }
}
