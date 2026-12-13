// 已遵守 Clean Code 规范版本：v1.0
package com.pilot.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import jakarta.servlet.MultipartConfigElement;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.pilot.core.permission.PermissionMode;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.model.ModelCatalogService;
import com.pilot.server.model.ModelProperties;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.settings.SettingsController;
import com.pilot.server.store.InMemorySettingsStore;
import com.pilot.server.voice.VoiceLimits;

/** 验证编码前计划审批开关的默认值、持久化恢复与 {@link SettingsController} 契约。 */
class WorkflowSettingsTest {
    @Test
    void smartDefaultsAndStorePersistenceWorkAsExpected() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        WorkflowSettings settings = new WorkflowSettings(true, 3, 2, true, false, store);
        assertFalse(settings.planApprovalBeforeEdit());
        assertFalse(settings.updatePlanApprovalBeforeEdit(true));
        assertTrue(settings.planApprovalBeforeEdit());
        assertEquals("true", store.find(WorkflowSettings.PLAN_APPROVAL_KEY).orElse(""));

        WorkflowSettings reloaded = new WorkflowSettings(true, 3, 2, true, false, store);
        assertTrue(reloaded.planApprovalBeforeEdit());
        assertTrue(reloaded.updatePlanApprovalBeforeEdit(false));
        assertFalse(new WorkflowSettings(true, 3, 2, true, true, store).planApprovalBeforeEdit());
    }

    @Test
    void malformedStoredValueFallsBackToConfiguredDefault() {
        InMemorySettingsStore store = new InMemorySettingsStore();
        store.save(WorkflowSettings.PLAN_APPROVAL_KEY, "unexpected-value");
        WorkflowSettings fallbackOff = new WorkflowSettings(true, 3, 2, true, false, store);
        WorkflowSettings fallbackOn = new WorkflowSettings(true, 3, 2, true, true, store);
        assertFalse(fallbackOff.planApprovalBeforeEdit());
        assertTrue(fallbackOn.planApprovalBeforeEdit());
    }

    @Test
    void settingsEndpointReportsUnreadyBeforeWorkflowWiringAndRoundTripsUpdates() throws Exception {
        InMemorySettingsStore store = new InMemorySettingsStore();
        SettingsController controller = controller(store);
        MockMvc unreadyMvc = MockMvcBuilders.standaloneSetup(controller).build();
        unreadyMvc.perform(get("/api/settings")).andExpect(status().isOk())
            .andExpect(jsonPath("$.planApprovalBeforeEdit").value(false));
        unreadyMvc.perform(
            put("/api/settings/plan-approval").contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
            .andExpect(status().isServiceUnavailable());

        controller.setWorkflowSettings(new WorkflowSettings(true, 3, 2, true, false, store));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(
            put("/api/settings/plan-approval").contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":true}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.planApprovalBeforeEdit").value(true));
        mvc.perform(put("/api/settings/plan-approval").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isBadRequest());
        mvc.perform(put("/api/settings/plan-approval")).andExpect(status().isBadRequest());
        mvc.perform(
            put("/api/settings/plan-approval").contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.planApprovalBeforeEdit").value(false));
    }

    private static SettingsController controller(InMemorySettingsStore store) {
        AgentProperties properties = new AgentProperties(".", PermissionMode.AUTO, 120, 3, 5, 300, 4, 120_000, false);
        var multipartProvider = new StaticListableBeanFactory().getBeanProvider(MultipartConfigElement.class);
        return new SettingsController(new PermissionSettings(properties, store),
            new CompletionGateSettings(properties, store),
            new ModelSettings(new ModelProperties("", "http://localhost", "", List.of()), store),
            mock(ModelCatalogService.class), AttachmentLimits.defaults(), new VoiceLimits(multipartProvider, 120));
    }
}
