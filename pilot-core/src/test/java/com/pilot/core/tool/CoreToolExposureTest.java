package com.pilot.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.pilot.core.message.ToolNames;
import com.pilot.core.model.ModelProfile;

class CoreToolExposureTest {

    @Test
    void identifiesModelFamiliesAcrossOfficialAndRelayEndpoints() {
        for (String model : List.of("gpt-5.4", "gpt-6-sol", "openai/gpt-5-codex", "codex-mini", "o3")) {
            ModelProfile profile =
                ModelProfile.resolve(null, model, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
            assertEquals(CoreToolExposure.ModelFamily.OPENAI, CoreToolExposure.resolveModelFamily(profile), model);
        }
        for (String model : List.of("claude-sonnet-4-6", "anthropic/claude-opus-4-6")) {
            ModelProfile profile =
                ModelProfile.resolve(null, model, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
            assertEquals(CoreToolExposure.ModelFamily.CLAUDE, CoreToolExposure.resolveModelFamily(profile), model);
        }
        ModelProfile compatClaude = ModelProfile.resolve(null, "custom-alias",
            ModelProfile.PROVIDER_ANTHROPIC_COMPATIBLE, null, null, null, null, null, null);
        assertEquals(CoreToolExposure.ModelFamily.CLAUDE, CoreToolExposure.resolveModelFamily(compatClaude));

        for (String model : List.of("gemini-2.5-pro", "google/gemini-3-pro")) {
            ModelProfile profile =
                ModelProfile.resolve(null, model, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
            assertEquals(CoreToolExposure.ModelFamily.GEMINI, CoreToolExposure.resolveModelFamily(profile), model);
        }
        for (String model : List.of("deepseek-chat", "deepseek/deepseek-reasoner")) {
            ModelProfile profile =
                ModelProfile.resolve(null, model, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
            assertEquals(CoreToolExposure.ModelFamily.DEEPSEEK, CoreToolExposure.resolveModelFamily(profile), model);
        }
        assertEquals(CoreToolExposure.ModelFamily.OTHER, CoreToolExposure.resolveModelFamily(null));
    }

    @Test
    void alignsEditModePerModelFamilyWithoutConflictingEditParadigms() {
        ModelProfile codex = ModelProfile.resolve(null, "gpt-5.3-codex", ModelProfile.PROVIDER_GENERIC, null, null,
            null, null, null, null);
        CoreToolExposure.EditMode codexMode = CoreToolExposure.resolveEditMode(codex, "auto");
        assertEquals(CoreToolExposure.EditMode.PATCH_ONLY, codexMode);
        assertEquals(Set.of(ToolNames.APPLY_PATCH), CoreToolExposure.canonicalEditTools(codexMode));
        assertFalse(CoreToolExposure.hasConflictingEditParadigms(CoreToolExposure.canonicalEditTools(codexMode)));

        for (String model : List.of("claude-sonnet-4-6", "gemini-2.5-pro", "deepseek-chat")) {
            ModelProfile profile =
                ModelProfile.resolve(null, model, ModelProfile.PROVIDER_GENERIC, null, null, null, null, null, null);
            CoreToolExposure.EditMode mode = CoreToolExposure.resolveEditMode(profile, "auto");
            assertEquals(CoreToolExposure.EditMode.EDIT_AND_CREATE, mode, model);
            assertTrue(CoreToolExposure.isSessionDeferred(ToolNames.APPLY_PATCH, mode), model);
            assertFalse(CoreToolExposure.isSessionDeferred(ToolNames.EDIT_FILE, mode), model);
            assertFalse(CoreToolExposure.hasConflictingEditParadigms(CoreToolExposure.canonicalEditTools(mode)), model);
        }

        assertTrue(CoreToolExposure.hasConflictingEditParadigms(Set.of(ToolNames.EDIT_FILE, ToolNames.APPLY_PATCH)));
    }
}
