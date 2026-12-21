package com.pilot.core.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class VerificationCheckTest {
    @Test
    void distinguishesExecutingTestsFromEnumeratingCompilingOrSkippingThem() {
        for (String command : List.of("mvn test -DskipTests", ".\\mvnw.cmd -Dmaven.test.skip=true verify",
            "./mvnw test -DskipTests=true", "npx jest --listTests", "npx playwright test --list",
            "npm run test -- --listTests", "pytest --collect-only", "python -m pytest --co", "go test -list . ./...",
            "go test -list=Test ./...", "cargo test --no-run", "cargo test -- --list", "./gradlew test --dry-run",
            "dotnet test --list-tests", "npx vitest list", "ctest -N")) {
            assertFalse(VerificationCheck.passingKind(command + " → exit 0") == VerificationCheck.Kind.TEST, command);
        }
        for (String command : List.of("mvn test -DskipTests=false", "mvn -Dmaven.test.skip=false verify",
            "pytest -v tests/", "go test -v ./...", "pytest --collect-only && pytest tests/",
            "npx jest --listTests=false", "cargo test --lib", "npx playwright test list.spec.ts")) {
            assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind(command + " → exit 0"), command);
        }
    }

    @Test
    void aRetryMustCoverTheSameCaseSensitiveTargetAndModule() {
        for (String other : List.of("mvn -pl api test -Dtest=UrlTest", "mvn -pl web test -Dtest=URLTest",
            "mvn -pl api test -Dtest=URLTest -Pother", "pytest tests/test_url.py")) {
            var statuses = new LinkedHashMap<String, Boolean>();
            assertTrue(VerificationCheck.updateCommandStatuses(statuses,
                List.of("mvn -pl api test -Dtest=URLTest → exit 1", other + " → exit 0")), other);
            assertFalse(VerificationCheck.updateCommandStatuses(statuses,
                List.of("mvn -q -pl api test -Dtest=URLTest → exit 0")), other);
        }
        assertTrue(VerificationCheck.updateCommandStatuses(new HashMap<>(),
            List.of("pytest tests/test_Login.py → exit 1", "pytest tests/test_login.py → exit 0")));
    }

    @Test
    void requiresBothAQualifyingCommandAndSuccessfulFinalExitCode() {
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind("mvn -Dlabel=exit_1 test → exit 0"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.passingKind("mvn test → exit 1"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.passingKind("git status → exit 0"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.passingKind("node --version → exit 0"));
    }

    @Test
    void exposesTypedKindsForSupportedVerificationFamilies() {
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npm test"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.passingKind("npm --prefix pilot-web test → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind(".\\mvnw.cmd test → exit 0"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.passingKind("npm --prefix pilot-web run check → exit 0"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.passingKind("node scripts/check.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.passingKind("node scripts/typecheck.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.passingKind("node scripts/results-smoke.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.passingKind("node .\\scripts\\results-smoke.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.passingKind("node scripts/verify-results.test.js → exit 0"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.passingKind("node scripts/verify-contracts.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.BUILD,
            VerificationCheck.passingKind("node scripts/build-assets.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.OTHER,
            VerificationCheck.passingKind("node scripts/results-smoke.mjs → exit 1"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.passingKind("node scripts/check.mjs → exit 1"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.passingKind("node scripts/notcheck.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.OTHER,
            VerificationCheck.passingKind("node scripts/my-results-smoke-helper.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("pnpm -C packages/ui test"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npm --prefix=pilot-web test"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("javac Main.java"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("npx eslint ."));
        assertEquals(VerificationCheck.Kind.FORMAT_CHECK, VerificationCheck.classifyCommand("cargo fmt --check"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("ctest --output-on-failure"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("make typecheck"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npm run behaviour"));
    }

    @Test
    void rejectsVersionHelpAndEnvironmentProbes() {
        for (String command : List.of("javac -version", "rustc --version", "tsc --version", "ctest --version",
            "pytest --version", "python -m pytest --help", "npx eslint --version", "npx jest --help",
            "mvn --version test", "gradlew --version test", "cargo metadata", "java -version")) {
            assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand(command), command);
        }
    }

    @Test
    void acceptsOnlyKnownDirectShellWrappers() {
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("bash ./mvnw test"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("sh ./gradlew build"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("bash -lc ./mvnw test"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("bash ./verify.sh"));
    }

    @Test
    void doesNotInferTestsFromArbitraryTaskOrRunnerNames() {
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("gradlew latest"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("gradlew testClasses"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("gradlew testDebugUnitTest"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("npm run contest"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("npx playwright install"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("npx cypress open"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npx playwright test"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npx cypress run"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("npm --prefix test"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("npm --unknown project test"));
    }

    @Test
    void recognizesEnvPrefixedAndDirectLocalTestRunnersAcrossPlatforms() {
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind(
            "env NODE_ENV=test ./node_modules/.bin/mocha --exit packages/material-ui/src/Select/Select.test.js → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind(
            "cross-env BABEL_ENV=test yarn test:unit packages/material-ui/src/Select/Select.test.js → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("NODE_ENV=test ./node_modules/.bin/vitest run src/foo.spec.ts"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand(".\\node_modules\\.bin\\mocha.cmd --exit test.js"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.classifyCommand(".\\node_modules\\.bin\\eslint.cmd src/app.ts"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("pnpm exec mocha test.js"));

        for (String rejected : List.of("env --version", "env -S mocha",
            "env NODE_ENV=test ./node_modules/.bin/mocha --version", "NODE_ENV=test git status",
            "cross-env NODE_ENV=test", "./node_modules/.bin/playwright install")) {
            assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand(rejected), rejected);
        }
    }

    @Test
    void supportsAndChainsAndExpandedToolchainsWhileRejectingExitCodeMaskingOperators() {
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.passingKind("cd backend && pytest -q → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.passingKind("cd pilot-web/frontend && npm run build && npm test → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("uv run pytest tests/"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("poetry run mypy src/"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("bundle exec rspec"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("phpunit tests/"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("swift test"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("mix test"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("bazel test //..."));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("cmake --build build"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("deno test"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("shellcheck run.sh"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("bash -n deploy.sh"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("python3 -m py_compile app.py"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("tsc"));

        // 管道、分号、||、后台 & 仍可能掩盖上游测试退出码，不得放行
        for (String unsafe : List.of("pytest | tail -n 20", "pytest || true", "pytest; echo done",
            "pytest & echo ok")) {
            assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand(unsafe), unsafe);
        }
    }

    @Test
    void recognizesMonorepoJsTsPackageManagerFiltersRunnersAndCompoundScripts() {
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("pnpm --filter @vue/runtime-core test"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("pnpm -F @vue/compiler-sfc test:unit"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("yarn workspace @mui/material test-unit"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("yarn mocha packages/material-ui/src/Select/Select.test.js"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("pnpm vitest run packages/reactivity"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("pnpx vitest run"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("bunx jest src/app.test.ts"));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("node ./node_modules/.bin/mocha --exit test.js"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npm run unit-test"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("npm run type-check"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("yarn check-types"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("yarn tsc --noEmit"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("pnpm -r build-packages"));

        // 仍拒绝假阳性前缀与探针
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("yarn mocha --version"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand("npm run contest"));
    }

    @Test
    void classifiesNodeCheckScriptsIncludingHyphenatedCheckMjs() {
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.passingKind("node scripts/check-doc-links.mjs → exit 0"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.passingKind("node ./scripts/check-schema.mjs → exit 0"));
        assertTrue(VerificationCheck.isFailing("node scripts/check-doc-links.mjs → exit 1"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.passingKind("node scripts/notcheck.mjs → exit 0"));
    }

    @Test
    void distinguishesStandaloneDocHtmlFromProjectSourceHtml() {
        assertFalse(VerificationCheck.touchesVerifiableCode(List.of("docs/pilot-overview-interactive.html")));
        assertFalse(VerificationCheck.touchesVerifiableCode(List.of("./docs/guide/index.htm")));
        assertFalse(VerificationCheck.touchesVerifiableCode(List.of("pilot-web/docs/overview.html")));
        assertFalse(VerificationCheck.touchesVerifiableCode(List.of("reports/audit.html", "README.md", "arch.svg")));
        assertFalse(VerificationCheck.touchesVerifiableCode(List.of("overview.html")));

        assertTrue(VerificationCheck.touchesVerifiableCode(List.of("src/index.html")));
        assertTrue(VerificationCheck.touchesVerifiableCode(List.of("src/main/resources/templates/home.html")));
        assertTrue(VerificationCheck.touchesVerifiableCode(List.of("src/docs/help.html")));
        assertTrue(VerificationCheck.touchesVerifiableCode(List.of("pilot-web/frontend/index.html")));
        assertTrue(VerificationCheck.touchesVerifiableCode(List.of("index.html")));
        assertTrue(
            VerificationCheck.touchesVerifiableCode(List.of("docs/pilot-overview-interactive.html", "src/App.java")));
    }

    @Test
    void validatesStandaloneDeliverableChecksStrictlyWithoutWeakeningCodeGate() {
        String htmlCheck = "node -e \"const fs=require('fs'); const html=fs.readFileSync('docs/canvas.html','utf8'); "
            + "if(!html.includes('</html>')) process.exit(1); new Function(html.match(/<script>([\\\\s\\\\S]*)<\\\\/script>/)[1]);\" → exit 0";
        assertTrue(VerificationCheck.isPassingArtifactCheck(htmlCheck, "docs/canvas.html"));
        // 绝不放宽工程代码完成门禁：node -e 对 src/App.java 依然不计入 passingKind
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.passingKind(htmlCheck));

        // 含 help 字样变量名或注释的内联脚本不得被误判为 --help 探针
        String helpWordCheck =
            "node -e \"const fs=require('fs'); const helpText=fs.readFileSync('docs/canvas.html','utf8'); "
                + "if (!helpText.includes('<canvas')) process.exit(1);\" → exit 0";
        assertTrue(VerificationCheck.isPassingArtifactCheck(helpWordCheck, "docs/canvas.html"));

        // SVG Python XML 校验与专用静态校验器
        assertTrue(VerificationCheck.isPassingArtifactCheck(
            "python3 -c \"import xml.etree.ElementTree as ET; ET.parse('docs/arch.svg')\" → exit 0", "docs/arch.svg"));
        assertTrue(VerificationCheck.isPassingArtifactCheck("xmllint --noout docs/arch.svg → exit 0", "docs/arch.svg"));

        // 非 0 退出码、掩盖退出码管道、不同目标文件、无检查意图的探测与纯打印均不得算通过
        assertFalse(VerificationCheck.isPassingArtifactCheck(
            "node -e \"const fs=require('fs'); if(!fs.readFileSync('docs/canvas.html','utf8').includes('</html>')) process.exit(1);\" → exit 1",
            "docs/canvas.html"));
        assertTrue(VerificationCheck.isFailingArtifactCheck(
            "node -e \"const fs=require('fs'); if(!fs.readFileSync('docs/canvas.html','utf8').includes('</html>')) process.exit(1);\"",
            1, "docs/canvas.html"));
        assertFalse(VerificationCheck.isPassingArtifactCheck(htmlCheck, "docs/other.html"));
        assertFalse(VerificationCheck.isPassingArtifactCheck("node --version → exit 0", "docs/canvas.html"));
        assertFalse(VerificationCheck.isPassingArtifactCheck("cat docs/canvas.html → exit 0", "docs/canvas.html"));
        assertFalse(
            VerificationCheck.isPassingArtifactCheck("node -e \"console.log(1)\" → exit 0", "docs/canvas.html"));
        assertFalse(VerificationCheck.isPassingArtifactCheck(
            "node -e \"console.log(require('fs').readFileSync('docs/canvas.html','utf8'))\" → exit 0",
            "docs/canvas.html"));
        assertFalse(VerificationCheck.isPassingArtifactCheck(
            "node -e \"require('fs').readFileSync('docs/canvas.html','utf8')\" | tail -1 → exit 0",
            "docs/canvas.html"));
    }

    @Test
    void classifiesCheckSummaryRegardlessOfExitCodeOrStatus() {
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifySummary("mvn test → exit 0"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifySummary("mvn test → exit 1"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifySummary("mvn compile → exit 1"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.classifySummary("mvn spotless:check → exit 1"));
        assertEquals(VerificationCheck.Kind.FORMAT_CHECK,
            VerificationCheck.classifySummary("git diff --check → exit 1"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifySummary("mvn test → TIMED_OUT（进程退出码 0）"));
        assertEquals(VerificationCheck.Kind.BUILD,
            VerificationCheck.classifySummary("mvn compile → CHANGE_TRACKING_INCOMPLETE"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifySummary("git status → exit 0"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifySummary("git diff → exit 0"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifySummary("grep -rn foo src/ → exit 1"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifySummary("ls -la → exit 0"));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifySummary(null));
        assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifySummary("   "));
    }

    @Test
    void detectsRoutineVcsTasksWithoutMatchingCodingOrDiagnosticGoals() {
        assertTrue(VerificationCheck.isRoutineVcsTask("把代码按照功能提交推送一下"));
        assertTrue(VerificationCheck.isRoutineVcsTask("把代码提交一下"));
        assertTrue(VerificationCheck.isRoutineVcsTask("按照功能拆分多个提交"));
        assertTrue(VerificationCheck.isRoutineVcsTask("把当前改动提交并推送到 master"));
        assertTrue(VerificationCheck.isRoutineVcsTask("git commit and push changes by feature"));
        assertTrue(VerificationCheck.isRoutineVcsTask("git push origin master"));

        assertFalse(VerificationCheck.isRoutineVcsTask("排查线上死锁后修复并提交代码"));
        assertFalse(VerificationCheck.isRoutineVcsTask("修复登录 bug 并推送到 dev"));
        assertFalse(VerificationCheck.isRoutineVcsTask("重构验证门禁后按功能提交代码"));
        assertFalse(VerificationCheck.isRoutineVcsTask("优化代码后提交"));
        assertFalse(VerificationCheck.isRoutineVcsTask("新增单测并提交"));
        assertFalse(VerificationCheck.isRoutineVcsTask("修复表单提交按钮样式"));
        assertFalse(VerificationCheck.isRoutineVcsTask("给登录页加个提交按钮"));
        assertFalse(VerificationCheck.isRoutineVcsTask(""));
        assertFalse(VerificationCheck.isRoutineVcsTask(null));
    }

    @Test
    void rejectsSkippedAndDryRunTestBypasses() {
        for (String skippedTest : List.of("mvn test -DskipTests", "mvn test -DskipTests=true",
            "mvn test -Dmaven.test.skip=true", "gradle test -x test", "./gradlew test --exclude-task=test",
            "gradle build --dry-run", "pytest --collect-only", "python -m pytest --co", "vitest run --list",
            "jest --listTests", "cargo test --list", "go test -list .", "go test -run ^$")) {
            assertEquals(VerificationCheck.Kind.OTHER, VerificationCheck.classifyCommand(skippedTest), skippedTest);
        }
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("mvn verify -DskipTests"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("gradle build -x test"));
        assertEquals(VerificationCheck.Kind.BUILD, VerificationCheck.classifyCommand("cargo test --no-run"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("mvn test -DskipTests=false"));
    }

    @Test
    void treatsLocalRuntimeConfigDirsAsNonVerifiableWithoutMarkingAsScratch() {
        assertTrue(VerificationCheck.isLocalRuntimeConfigPath(".local-run/gateway/config/rover-gateway.yml"));
        assertTrue(VerificationCheck.isLocalRuntimeConfigPath(".pilot-run-dev/application.yml"));
        assertFalse(VerificationCheck.isLocalRuntimeConfigPath("config/application.yml"));
        assertFalse(VerificationCheck.isVerifiableFile(".local-run/gateway/config/rover-gateway.yml"));
        assertEquals(null, VerificationCheck.scratchToken(".local-run/gateway/config/rover-gateway.yml"));
    }

    @Test
    void treatsRuntimeDataAndFixtureJsonAsNonVerifiableWhileKeepingConfigManifestsVerifiable() {
        for (String dataJson : List.of("data/store.json", "./data/orders.json", "backend/data/store.json",
            "data\\store.json", "fixtures/orders.json", "tests/fixtures/users.json", "mock/response.json",
            "mocks/orders.json", "seeds/initial.json", "seed/dev.json")) {
            assertFalse(VerificationCheck.isVerifiableFile(dataJson), dataJson);
            assertFalse(VerificationCheck.touchesVerifiableCode(List.of(dataJson)), dataJson);
        }

        for (String configOrCode : List.of("package.json", "web/package.json", "tsconfig.json", "tsconfig.app.json",
            "jsconfig.json", "biome.json", "settings.json", ".pilot/settings.json", "schema.json", "app.config.json",
            "data/app.config.json", "data/schema.json", "data/order.schema.json", "data/settings.json",
            "data/.eslintrc.json", "src/i18n/zh.json", "data/store.js")) {
            assertTrue(VerificationCheck.isVerifiableFile(configOrCode), configOrCode);
            assertTrue(VerificationCheck.touchesVerifiableCode(List.of(configOrCode)), configOrCode);
        }
    }

    @Test
    void broaderPassingMavenRunSupersedesEarlierNarrowOrMissingAlsoMakeFailure() {
        assertTrue(
            VerificationCheck.supersedes("mvn -pl rover-gateway-core -am test", "mvn -pl rover-gateway-core test"));
        assertTrue(VerificationCheck.supersedes("mvn -pl rover-gateway-core -am test",
            "mvn -pl rover-gateway-core -Dtest=GatewayConfigActionStoreTest test"));
        assertTrue(VerificationCheck.supersedes("mvn test", "mvn -pl rover-gateway-core test"));
        assertFalse(VerificationCheck.supersedes("mvn -pl rover-common test", "mvn -pl rover-gateway-core test"));
        assertFalse(VerificationCheck.supersedes("mvn -pl rover-gateway-core -Dtest=OtherTest test",
            "mvn -pl rover-gateway-core -Dtest=GatewayConfigActionStoreTest test"));
        assertFalse(VerificationCheck.supersedes("mvn -pl rover-gateway-core -DskipTests package",
            "mvn -pl rover-gateway-core test"));

        Map<String, Boolean> statuses = new LinkedHashMap<>();
        assertTrue(
            VerificationCheck.updateCommandStatuses(statuses, List.of("mvn -pl rover-gateway-core test → exit 1")));
        assertFalse(
            VerificationCheck.updateCommandStatuses(statuses, List.of("mvn -pl rover-gateway-core -am test → exit 0")));
    }

    @Test
    void mavenSupersedesEnforcesLifecycleHierarchyValueFlagsAndEnvParity() {
        // 严格生命周期等级：test / surefire:test 绝不能覆盖失败的 verify / package / install，或漏掉自定义插件目标
        assertFalse(VerificationCheck.supersedes("mvn test", "mvn verify"));
        assertFalse(VerificationCheck.supersedes("mvn surefire:test", "mvn verify"));
        assertFalse(VerificationCheck.supersedes("mvn surefire:test", "mvn test"));
        assertFalse(VerificationCheck.supersedes("mvn test", "mvn package"));
        assertFalse(VerificationCheck.supersedes("mvn test", "mvn test checkstyle:check"));
        assertTrue(VerificationCheck.supersedes("mvn verify", "mvn test"));
        assertTrue(VerificationCheck.supersedes("mvn verify", "mvn compile"));
        assertTrue(VerificationCheck.supersedes("mvn -pl mod -am verify", "mvn -pl mod package"));

        // 带值选项（-f / -P / -s）绝不能跨 POM 或跨 profile 误覆盖
        assertFalse(VerificationCheck.supersedes("mvn -f a/pom.xml test", "mvn -f b/pom.xml test"));
        assertFalse(VerificationCheck.supersedes("mvn -P fast test", "mvn -P full test"));
        assertFalse(VerificationCheck.supersedes("mvn -s a.xml test", "mvn -s b.xml test"));
        assertTrue(VerificationCheck.supersedes("mvn -f a/pom.xml -pl mod -am test", "mvn -f a/pom.xml -pl mod test"));

        // 环境变量前缀一致时允许覆盖（如 JAVA_HOME=/jdk17），不一致时严格拒绝；支持 -pl=mod、引号与类覆盖单测方法
        assertTrue(VerificationCheck.supersedes("JAVA_HOME=/jdk17 mvn -pl=mod -am test",
            "JAVA_HOME=/jdk17 mvn -pl mod -Dtest=\"FooTest#bar\" test"));
        assertTrue(
            VerificationCheck.supersedes("mvn -pl mod -Dtest=FooTest test", "mvn -pl mod -Dtest=FooTest#bar test"));
        assertFalse(VerificationCheck.supersedes("JAVA_HOME=/jdk17 mvn test", "JAVA_HOME=/jdk25 mvn test"));
        assertTrue(VerificationCheck.supersedes("cd sub && mvn -pl mod -am test", "cd sub && mvn -pl mod test"));
        assertFalse(VerificationCheck.supersedes("cd sub-a && mvn test", "cd sub-b && mvn test"));
    }

    @Test
    void supersedesSupportsGradlePytestGoAndCargoNarrowToBroadRecovery() {
        // Gradle
        assertTrue(VerificationCheck.supersedes("./gradlew test", "./gradlew :core:test"));
        assertTrue(
            VerificationCheck.supersedes("./gradlew :core:test", "./gradlew :core:test --tests com.demo.Foo.bar"));
        assertTrue(VerificationCheck.supersedes("./gradlew check", "./gradlew :core:test"));
        assertFalse(VerificationCheck.supersedes("./gradlew check -x test", "./gradlew test"));
        assertFalse(VerificationCheck.supersedes("./gradlew :web:test", "./gradlew :core:test"));

        // Pytest
        assertTrue(VerificationCheck.supersedes("pytest", "pytest tests/test_auth.py::test_login"));
        assertTrue(VerificationCheck.supersedes("pytest tests/", "pytest tests/test_auth.py"));
        assertTrue(VerificationCheck.supersedes("python3 -m pytest", "python3 -m pytest -k login tests/test_auth.py"));
        assertFalse(VerificationCheck.supersedes("pytest -k other", "pytest tests/test_auth.py"));

        // Go
        assertTrue(VerificationCheck.supersedes("go test ./...", "go test ./pkg/auth"));
        assertTrue(VerificationCheck.supersedes("go test ./...", "go test -run TestLogin ./pkg/auth"));
        assertFalse(VerificationCheck.supersedes("go test ./...", "go test -race ./..."));

        // Cargo
        assertTrue(VerificationCheck.supersedes("cargo test", "cargo test -p core auth::login"));
        assertTrue(VerificationCheck.supersedes("cargo test -p core", "cargo test -p core auth::login"));
        assertFalse(VerificationCheck.supersedes("cargo test", "cargo test --features tls"));
        assertFalse(VerificationCheck.supersedes("cargo test -p web", "cargo test -p core"));
    }

    @Test
    void broadEnvOnlySuiteFailureClassifiesHostEnvNoiseWithoutMaskingRealFailures() {
        assertTrue(VerificationCheck.isBroadEnvOnlySuiteFailure("mvn -pl rover-gateway-core test",
            "Tests run: 547, Failures: 0, Errors: 45\nIOException: Failed to delete temp directory"));
        assertTrue(VerificationCheck.isBroadEnvOnlySuiteFailure("mvn -pl rover-gateway-core test",
            "Tests run: 4, Failures: 0, Errors: 4\nCannot run program \"python3\": CreateProcess error=2"));
        assertTrue(VerificationCheck.isBroadEnvOnlySuiteFailure("mvn test",
            "Tests run: 10, Failures: 0, Errors: 1\nUnix domain sockets are not supported"));
        // 窄范围定向测试失败、真实断言失败、编译/Checkstyle 失败一律不得放行
        assertFalse(VerificationCheck.isBroadEnvOnlySuiteFailure("mvn -pl rover-gateway-core -Dtest=FooTest test",
            "Tests run: 1, Failures: 0, Errors: 1\nIOException: Failed to delete temp directory"));
        assertFalse(VerificationCheck.isBroadEnvOnlySuiteFailure("mvn -pl rover-gateway-core test",
            "Tests run: 547, Failures: 1, Errors: 45\nIOException: Failed to delete temp directory"));
        assertFalse(VerificationCheck.isBroadEnvOnlySuiteFailure("mvn -pl rover-gateway-core test",
            "[ERROR] COMPILATION ERROR\nFailed to delete temp directory"));
        assertFalse(VerificationCheck.isBroadEnvOnlySuiteFailure("mvn -pl rover-gateway-core test",
            "You have 1 Checkstyle violation.\nFailed to delete temp directory"));
    }

    @Test
    void classifiesDomainCheckScriptsAsTestAndResolvesPackageFilterAndNodeSupersedes(
        @org.junit.jupiter.api.io.TempDir Path tempDir) throws IOException {
        // 1. 业务域 check:* 与 scripts/check-*.cjs 判 TEST，静态分析 check:types / biome:check / node --check 仍判 STATIC_ANALYSIS
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("pnpm run check:mail"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("npm run check:auth"));
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("node scripts/check-mail.cjs"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("pnpm run check:types"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("pnpm run biome:check"));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS, VerificationCheck.classifyCommand("node --check a.js"));

        // 2. 上下文感知 classifyCommand(cmd, workingDir) 读取 package.json 脚本体 + package.json#name 解析 --filter / -w
        Path webApp = Files.createDirectories(tempDir.resolve("apps/web"));
        Files.writeString(webApp.resolve("package.json"), """
            {
              "name": "@org/web",
              "scripts": {
                "check:mail": "node scripts/check-mail.cjs",
                "check:types": "tsc --noEmit",
                "custom-verify": "vitest run src/mail.test.ts"
              }
            }
            """);
        assertEquals(VerificationCheck.Kind.TEST, VerificationCheck.classifyCommand("pnpm run check:mail", webApp));
        assertEquals(VerificationCheck.Kind.STATIC_ANALYSIS,
            VerificationCheck.classifyCommand("pnpm run check:types", webApp));
        assertEquals(VerificationCheck.Kind.TEST,
            VerificationCheck.classifyCommand("pnpm --filter @org/web run custom-verify", tempDir));
        assertTrue(VerificationCheck.coversTestScope(tempDir, webApp, "node", "pnpm test",
            List.of("pnpm --filter @org/web run check:mail → exit 0")));
        assertTrue(VerificationCheck.coversTestScope(tempDir, webApp, "node", "pnpm test",
            List.of("npm -w @org/web run check:mail → exit 0")));

        // 3. Node / Jest / Vitest supersedes：全量 pnpm test 覆盖单文件 jest/vitest 失败，反向不覆盖
        assertTrue(VerificationCheck.supersedes("pnpm test", "npx jest a.test.ts"));
        assertTrue(VerificationCheck.supersedes("pnpm test", "npx vitest run src/a.test.ts"));
        assertTrue(VerificationCheck.supersedes("npx jest", "npx jest a.test.ts"));
        assertTrue(VerificationCheck.supersedes("npx vitest run src/", "npx vitest run src/a.test.ts"));
        assertTrue(VerificationCheck.supersedes("node --test", "node --test a.test.mjs"));
        assertFalse(VerificationCheck.supersedes("npx jest a.test.ts", "pnpm test"));
        assertFalse(VerificationCheck.supersedes("npx jest a.test.ts", "npx jest b.test.ts"));
        assertFalse(VerificationCheck.supersedes("pnpm --filter @org/a test", "pnpm --filter @org/b test"));
    }
}
