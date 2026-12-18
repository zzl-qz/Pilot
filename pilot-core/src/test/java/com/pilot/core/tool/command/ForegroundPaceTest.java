package com.pilot.core.tool.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ForegroundPaceTest {
    @Test
    void buildTypecheckLintAndTestCommandsAreAllowedToStayQuiet() {
        assertEquals(60_000L, ForegroundPace.SILENCE_LIMIT_MS);
        for (String longCmd : new String[] {"mvn -q test", "mvn compile", "gradle check", "npm test",
            "npm run test:composer", "pnpm run lint", "pnpm build", "yarn typecheck", "bun test", "npx playwright test",
            "vitest run", "cargo test", "cargo build --release", "tsc --noEmit", "vue-tsc --noEmit", "vite build",
            "next build", "turbo run build", "nx test web", "biome check .", "eslint src", "mypy src", "pyright",
            "go test ./...", "go build ./...", "make -j4", "cmake --build build", "pip install -e .", "uv sync",
            "poetry install", "pytest -q", "dotnet test", "node --test"}) {
            assertTrue(ForegroundPace.expectsLong(longCmd), "应识别为长耗时命令: " + longCmd);
        }
        for (String quickCmd : new String[] {"mvn -v", "cargo --version", "tsc --version", "pnpm -v", "go version",
            "git status", "ls -la", "echo ok"}) {
            assertFalse(ForegroundPace.expectsLong(quickCmd), "快速查看命令不应判为长耗时: " + quickCmd);
        }
    }

    @Test
    void silenceReleasesOrdinaryCommandsAfter60sButNotLongOnes() {
        assertEquals(ForegroundPace.Release.NONE, ForegroundPace.release(false, 30_000, 30_000,
            ForegroundPace.SILENCE_LIMIT_MS, ForegroundPace.HOLD_LIMIT_MS));
        assertEquals(ForegroundPace.Release.SILENT, ForegroundPace.release(false, 60_000, 60_000,
            ForegroundPace.SILENCE_LIMIT_MS, ForegroundPace.HOLD_LIMIT_MS));
        assertEquals(ForegroundPace.Release.NONE, ForegroundPace.release(true, 60_000, 60_000,
            ForegroundPace.SILENCE_LIMIT_MS, ForegroundPace.HOLD_LIMIT_MS));
        assertEquals(ForegroundPace.Release.STILL_WORKING, ForegroundPace.release(true, 1_000, 120_000,
            ForegroundPace.SILENCE_LIMIT_MS, ForegroundPace.HOLD_LIMIT_MS));
    }
}
