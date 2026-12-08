package com.pilot.core.quality;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class VerificationCheckTest {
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
}
