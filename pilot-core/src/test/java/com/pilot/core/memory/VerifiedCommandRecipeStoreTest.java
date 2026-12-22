package com.pilot.core.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pilot.core.memory.VerifiedCommandRecipe.Category;
import com.pilot.core.memory.VerifiedCommandRecipe.Observation;

class VerifiedCommandRecipeStoreTest {

    @Test
    void persistsOnlyExitZeroCommandsAndKeepsFastestWithAverageDuration(@TempDir Path workspace) throws Exception {
        Clock clock = Clock.fixed(Instant.parse("2026-06-01T10:00:00Z"), ZoneOffset.UTC);
        VerifiedCommandRecipeStore store = new VerifiedCommandRecipeStore(clock);

        assertFalse(
            store.recordSuccess(workspace, new Observation("pilot-core", Category.TEST, "sh mvnw test", 1, 800L)));
        assertTrue(store.loadRecipes(workspace).isEmpty());
        assertFalse(Files.exists(VerifiedCommandRecipeStore.resolveRecipeFile(workspace)));

        assertTrue(store.recordSuccess(workspace,
            new Observation("./pilot-core/", Category.TEST, "sh mvnw -pl pilot-core test", 0, 4_000L)));
        assertTrue(store.recordSuccess(workspace, new Observation("pilot-core\\", Category.TEST,
            "sh mvnw -q -pl pilot-core -Dtest=FastTest test", 0, 1_000L)));
        assertTrue(store.recordSuccess(workspace,
            new Observation("pilot-core", Category.TEST, "sh mvnw -pl pilot-core verify", 0, 7_000L)));

        Optional<VerifiedCommandRecipe> loaded = store.findRecipe(workspace, "pilot-core", Category.TEST);
        assertTrue(loaded.isPresent());
        assertEquals("sh mvnw -q -pl pilot-core -Dtest=FastTest test", loaded.get().command());
        assertEquals(1_000L, loaded.get().fastestDurationMs());
        assertEquals(4_000L, loaded.get().averageDurationMs());
        assertEquals(3, loaded.get().successCount());
    }

    @Test
    void scrubsSecretsBeforePersistingToDisk(@TempDir Path workspace) throws Exception {
        VerifiedCommandRecipeStore store = new VerifiedCommandRecipeStore();
        String rawCommand = "OPENAI_API_KEY=sk-live1234567890abcd curl -H 'Authorization: Bearer tok_supersecret99' "
            + "https://alice:topsecret@api.example.com/v1 --token mySecretVal99";

        assertTrue(store.recordSuccess(workspace, new Observation(".", Category.START, rawCommand, 0, 500L)));
        String diskJson =
            Files.readString(VerifiedCommandRecipeStore.resolveRecipeFile(workspace), StandardCharsets.UTF_8);

        assertFalse(diskJson.contains("sk-live1234567890abcd"), diskJson);
        assertFalse(diskJson.contains("tok_supersecret99"), diskJson);
        assertFalse(diskJson.contains("topsecret"), diskJson);
        assertFalse(diskJson.contains("mySecretVal99"), diskJson);
        assertTrue(diskJson.contains("***"), diskJson);
    }

    @Test
    void rendersDeterministicCompactPromptUnder300TokensAndStableAcrossTimestamps(@TempDir Path workspace) {
        VerifiedCommandRecipeStore earlierStore =
            new VerifiedCommandRecipeStore(Clock.fixed(Instant.parse("2026-06-01T08:00:00Z"), ZoneOffset.UTC));
        VerifiedCommandRecipeStore laterStore =
            new VerifiedCommandRecipeStore(Clock.fixed(Instant.parse("2026-06-02T19:30:00Z"), ZoneOffset.UTC));

        earlierStore.recordSuccess(workspace,
            new Observation("web", Category.TYPECHECK, "pnpm tsc --noEmit", 0, 1_200L));
        earlierStore.recordSuccess(workspace,
            new Observation(".", Category.BUILD, "sh mvnw -q test-compile", 0, 2_400L));
        earlierStore.recordSuccess(workspace, new Observation(".", Category.LINT, "sh mvnw spotless:check", 0, 900L));

        String firstRender = earlierStore.renderCompactPrompt(workspace);
        assertTrue(firstRender.startsWith("[Verified Commands]\n"));
        assertTrue(firstRender.indexOf("build (.)") < firstRender.indexOf("lint (.)"));
        assertTrue(firstRender.indexOf("lint (.)") < firstRender.indexOf("typecheck (web)"));
        assertFalse(firstRender.contains("2026-06-01"), "时间戳不得进入提示词以保持 KV Cache 前缀稳定");

        // 以不同时间重新落盘相同耗时时，渲染文本保持字节级一致
        laterStore.recordSuccess(workspace, new Observation(".", Category.LINT, "sh mvnw spotless:check", 0, 900L));
        assertEquals(firstRender, laterStore.renderCompactPrompt(workspace));
        assertTrue(VerifiedCommandRecipe.estimateTokens(firstRender) <= 300);

        for (int i = 0; i < 30; i++) {
            laterStore.recordSuccess(workspace, new Observation("service-" + i, Category.TEST,
                "sh mvnw -pl service-" + i + " test -DskipITs", 0, 1_500L));
        }
        String capped = laterStore.renderCompactPrompt(workspace, 300);
        assertTrue(VerifiedCommandRecipe.estimateTokens(capped) <= 300,
            "渲染结果超出 300 token 上限: " + VerifiedCommandRecipe.estimateTokens(capped));
        assertFalse(capped.isBlank());
    }

    @Test
    void degradesGracefullyOnCorruptOrIncompatibleJson(@TempDir Path workspace) throws Exception {
        Path recipeFile = VerifiedCommandRecipeStore.resolveRecipeFile(workspace);
        Files.createDirectories(recipeFile.getParent());
        Files.writeString(recipeFile, "{ broken json", StandardCharsets.UTF_8);

        VerifiedCommandRecipeStore store = new VerifiedCommandRecipeStore();
        assertEquals(List.of(), store.loadRecipes(workspace));
        assertEquals("", store.renderCompactPrompt(workspace));

        Files.writeString(recipeFile, "{\"version\": 99, \"recipes\": []}", StandardCharsets.UTF_8);
        assertEquals(List.of(), store.loadRecipes(workspace));
    }
}
