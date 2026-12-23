package com.pilot.server.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import jakarta.servlet.MultipartConfigElement;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.config.AgentProperties;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.model.ModelCatalogService;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.usage.BudgetSettings;
import com.pilot.server.voice.VoiceLimits;

/**
 * {@link SettingsController} 非回环单元测试：覆盖权限、沙箱、预算、模型配置端点与构造空参校验。
 */
class SettingsControllerTest {

    @Test
    void updatesPermissionSandboxBudgetAndModelDirectly() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        AgentProperties properties = new AgentProperties(".", PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, false);
        PermissionSettings permissions = new PermissionSettings(properties, store);
        CompletionGateSettings completionGate = new CompletionGateSettings(properties, store);
        ModelSettings modelSettings =
            new ModelSettings(new ModelProperties("gpt-a", "https://api.example/v1", "sk-secret", List.of("gpt-a")),
                store);
        ModelCatalogService catalog = mock(ModelCatalogService.class);
        when(catalog.fetchAvailableModels("https://api.example/v1", null)).thenReturn(List.of("gpt-a", "gpt-b"));
        when(catalog.scanLocalServices()).thenReturn(List.of());
        VoiceLimits voiceLimits =
            new VoiceLimits(new StaticListableBeanFactory().getBeanProvider(MultipartConfigElement.class), 120);

        SettingsController controller = new SettingsController(permissions, completionGate, modelSettings, catalog,
            AttachmentLimits.defaults(), voiceLimits);
        controller.setBudgetSettings(new BudgetSettings(store));

        SettingsController.SettingsResponse perm =
            controller.updatePermissionMode(new SettingsController.PermissionRequest("read_only"));
        assertEquals(PermissionMode.READ_ONLY.name(), perm.permissionMode());

        ResponseStatusException badPerm = assertThrows(ResponseStatusException.class,
            () -> controller.updatePermissionMode(new SettingsController.PermissionRequest("unknown")));
        assertEquals(HttpStatus.BAD_REQUEST, badPerm.getStatusCode());

        SettingsController.SettingsResponse sandbox =
            controller.updateSandbox(new SettingsController.SandboxRequest(null, "read_only"));
        assertEquals(SandboxMode.READ_ONLY.name(), sandbox.sandboxMode());

        SettingsController.SettingsResponse budget =
            controller.updateBudget(new SettingsController.BudgetRequest(3.5, 15.0));
        assertEquals(3.5, budget.runCostCapUsd());
        assertEquals(15.0, budget.dailyCostCapUsd());

        SettingsController.SettingsResponse updatedModel = controller.updateModel(new SettingsController.ModelRequest(
            null, "gpt-b", null, null, 64_000L, 4_096, "gpt-mini", "gpt-browser", "gpt-plan", "gpt-exec"));
        assertEquals("gpt-b", updatedModel.model());
        assertEquals("gpt-mini", updatedModel.childModel());
        assertEquals("gpt-browser", updatedModel.browserModel());
        assertEquals("gpt-plan", updatedModel.planningModel());
        assertEquals("gpt-exec", updatedModel.executionModel());
        assertTrue(updatedModel.modelApiKeySet());

        SettingsController.SettingsResponse cleared = controller.clearModelApiKey();
        assertFalse(cleared.modelApiKeySet());

        SettingsController.ModelsResponse models =
            controller.listModels(new SettingsController.ModelsRequest("https://api.example/v1", null));
        assertEquals(List.of("gpt-a", "gpt-b"), models.models());
        assertTrue(controller.scanLocalModels().services().isEmpty());
    }

    @Test
    void rejectsNullDependenciesOnConstruction() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        AgentProperties properties = new AgentProperties(".", PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, false);
        PermissionSettings permissions = new PermissionSettings(properties, store);
        CompletionGateSettings gate = new CompletionGateSettings(properties, store);
        ModelSettings models =
            new ModelSettings(new ModelProperties("", "http://localhost", "", List.of()), store);
        ModelCatalogService catalog = mock(ModelCatalogService.class);
        AttachmentLimits attachments = AttachmentLimits.defaults();
        VoiceLimits voice =
            new VoiceLimits(new StaticListableBeanFactory().getBeanProvider(MultipartConfigElement.class), 120);

        assertThrows(IllegalArgumentException.class,
            () -> new SettingsController(null, gate, models, catalog, attachments, voice));
        assertThrows(IllegalArgumentException.class,
            () -> new SettingsController(permissions, null, models, catalog, attachments, voice));
        assertThrows(IllegalArgumentException.class,
            () -> new SettingsController(permissions, gate, null, catalog, attachments, voice));
        assertThrows(IllegalArgumentException.class,
            () -> new SettingsController(permissions, gate, models, null, attachments, voice));
        assertThrows(IllegalArgumentException.class,
            () -> new SettingsController(permissions, gate, models, catalog, null, voice));
        assertThrows(IllegalArgumentException.class,
            () -> new SettingsController(permissions, gate, models, catalog, attachments, null));
    }
}
