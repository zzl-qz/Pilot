package com.pilot.server.settings;

import java.util.Arrays;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.core.exec.OsSandbox;
import com.pilot.core.exec.SandboxMode;
import com.pilot.core.permission.PermissionMode;
import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentLimits;
import com.pilot.server.config.CompletionGateSettings;
import com.pilot.server.config.WorkflowSettings;
import com.pilot.server.model.ModelCatalogService;
import com.pilot.server.model.ModelCatalogService.LocalModelService;
import com.pilot.server.model.ModelSettings;
import com.pilot.server.permission.PermissionSettings;
import com.pilot.server.usage.BudgetSettings;
import com.pilot.server.voice.VoiceLimits;

import lombok.RequiredArgsConstructor;

/**
 * 运行时设置：权限档位与模型配置。
 *
 * <p>两者都立即对后续请求生效并落盘，不需要重启服务；
 * API Key 只返回「是否已配置」和掩码，不回传明文。
 */
@RestController
@RequestMapping("/api/settings")
@RequiredArgsConstructor
public class SettingsController {
    private final PermissionSettings permissions;
    private final CompletionGateSettings completionGate;
    private final ModelSettings models;
    private final ModelCatalogService catalog;
    private final AttachmentLimits attachmentLimits;
    private final VoiceLimits voiceLimits;
    private BudgetSettings budgetSettings;
    private WorkflowSettings workflowSettings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setBudgetSettings(BudgetSettings budgetSettings) {
        this.budgetSettings = budgetSettings;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWorkflowSettings(WorkflowSettings workflowSettings) {
        this.workflowSettings = workflowSettings;
    }

    @GetMapping
    public SettingsResponse get() {
        return current();
    }

    @PutMapping("/permission-mode")
    public SettingsResponse updatePermissionMode(@RequestBody(required = false) PermissionRequest request) {
        String raw = Checks.isNotBlank(request == null ? null : request.mode(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "mode must not be blank"));
        try {
            permissions.update(PermissionMode.valueOf(raw.toUpperCase()));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "未知权限档位: " + request.mode() + "，可选: " + Arrays.toString(PermissionMode.values()));
        }
        return current();
    }

    @PutMapping("/completion-checks")
    public SettingsResponse updateCompletionChecks(@RequestBody(required = false) CompletionChecksRequest request) {
        Boolean enabled = Checks.isNotNull(request == null ? null : request.enabled(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled must not be null"));
        completionGate.update(enabled);
        return current();
    }

    @PutMapping("/plan-approval")
    public SettingsResponse updatePlanApproval(@RequestBody(required = false) PlanApprovalRequest request) {
        Boolean enabled = Checks.isNotNull(request == null ? null : request.enabled(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled must not be null"));
        Checks.isNotNull(workflowSettings,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "工作流配置未就绪"));
        workflowSettings.updatePlanApprovalBeforeEdit(enabled);
        return current();
    }

    @PutMapping("/sandbox")
    public SettingsResponse updateSandbox(@RequestBody(required = false) SandboxRequest request) {
        if (request != null && request.mode() != null && !request.mode().isBlank()) {
            try {
                permissions.updateSandboxMode(SandboxMode.parse(request.mode(), permissions.sandboxMode()));
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "未知沙箱模式: " + request.mode() + "，可选: " + Arrays.toString(SandboxMode.values()));
            }
            return current();
        }
        Boolean enabled = Checks.isNotNull(request == null ? null : request.enabled(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled 与 mode 至少提供一个"));
        permissions.updateSandboxEnabled(enabled);
        return current();
    }

    @PutMapping("/budget")
    public SettingsResponse updateBudget(@RequestBody(required = false) BudgetRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        Checks.isTrue(request.runCostCapUsd() != null || request.dailyCostCapUsd() != null,
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少需要提供一项费用上限"));
        Checks.isNotNull(budgetSettings, () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "预算配置未就绪"));
        try {
            budgetSettings.update(request.runCostCapUsd(), request.dailyCostCapUsd());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return current();
    }

    /**
     * 修改模型配置：字段留空表示保持原值，因此只改模型名时不必重填端点与 Key。
     * 保存后下一次模型调用即生效。
     */
    @PutMapping("/model")
    public SettingsResponse updateModel(@RequestBody(required = false) ModelRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        models.update(request.endpoint(), request.model(), request.apiKey(),
            Boolean.TRUE.equals(request.clearApiKey()));
        models.updateWindow(request.contextTokens(), request.maxOutputTokens());
        if (request.childModel() != null) {
            models.updateChild(request.childModel());
        }
        if (request.browserModel() != null) {
            models.updateBrowserModel(request.browserModel());
        }
        if (request.planningModel() != null || request.executionModel() != null) {
            models.updatePhaseModels(request.planningModel(), request.executionModel());
        }
        return current();
    }

    /**
     * 明确清除已保存的 API Key（幂等）。
     *
     * <p>与 PUT 里「apiKey 留空表示保持原值」区分开：清除是一个不会被误解的独立动作。
     * 清除结果会落盘并覆盖配置文件/环境变量里的默认值，重启后也不会自动回填。
     */
    @DeleteMapping("/model/api-key")
    public SettingsResponse clearModelApiKey() {
        models.update(null, null, null, true);
        return current();
    }

    /**
     * 获取端点上的可用模型清单：填好端点（和密钥）后不必再手抄模型名。
     *
     * <p>端点与密钥留空时回退到已保存值；请求由服务端代发，避免 CORS
     * 和浏览器直连第三方网关。探测只读：不落盘、不改当前配置、不回传密钥。
     * 上游失败（无效密钥、无此路由、超时等）映射 502，把具体原因带回响应体。
     */
    @PostMapping("/model/models")
    public ModelsResponse listModels(@RequestBody(required = false) ModelsRequest request) {
        String endpoint = request == null ? null : request.endpoint();
        String apiKey = request == null ? null : request.apiKey();
        return new ModelsResponse(catalog.fetchAvailableModels(endpoint, apiKey));
    }

    @PostMapping("/model/scan-local")
    public LocalModelsResponse scanLocalModels() {
        return new LocalModelsResponse(catalog.scanLocalServices());
    }

    private SettingsResponse current() {
        ModelSettings.Snapshot snapshot = models.snapshot();
        BudgetSettings.Snapshot budget =
            budgetSettings == null ? BudgetSettings.Snapshot.DISABLED : budgetSettings.snapshot();
        return new SettingsResponse(permissions.mode().name(),
            Arrays.stream(PermissionMode.values()).map(Enum::name).toList(), snapshot.model(), snapshot.endpoint(),
            snapshot.hasApiKey(), snapshot.maskedApiKey(), models.options(), attachmentLimits.budget(),
            voiceLimits.budget(), snapshot.contextTokens(), snapshot.maxOutputTokens(),
            snapshot.childModel() == null ? "" : snapshot.childModel(),
            snapshot.browserModel() == null ? "" : snapshot.browserModel(),
            snapshot.planningModel() == null ? "" : snapshot.planningModel(),
            snapshot.executionModel() == null ? "" : snapshot.executionModel(), completionGate.enabled(),
            workflowSettings != null && workflowSettings.planApprovalBeforeEdit(), permissions.sandboxEnabled(),
            permissions.sandboxMode().name(), OsSandbox.platformSandboxSummary(), budget.runCostCapUsd(),
            budget.dailyCostCapUsd());
    }

    public record SettingsResponse(String permissionMode, List<String> permissionModes, String model,
        String modelEndpoint, boolean modelApiKeySet, String modelApiKeyMasked, List<String> modelOptions,
        AttachmentLimits.Budget attachmentLimits, VoiceLimits.Budget voiceLimits, Long contextTokens,
        Integer maxOutputTokens, String childModel, String browserModel, String planningModel, String executionModel,
        boolean completionChecks, boolean planApprovalBeforeEdit, boolean sandboxEnabled, String sandboxMode,
        String sandboxStatus, double runCostCapUsd, double dailyCostCapUsd) {
    }

    public record PermissionRequest(String mode) {
    }

    public record CompletionChecksRequest(Boolean enabled) {
    }

    public record PlanApprovalRequest(Boolean enabled) {
    }

    public record SandboxRequest(Boolean enabled, String mode) {
    }

    public record BudgetRequest(Double runCostCapUsd, Double dailyCostCapUsd) {
    }

    /**
     * Jackson 3 对「缺失字段 + 基本类型」会按 null 处理并报错，
     * 所以 {@code clearApiKey} 用包装类型，缺省视为不清理。
     */
    public record ModelRequest(String endpoint, String model, String apiKey, Boolean clearApiKey, Long contextTokens,
        Integer maxOutputTokens, String childModel, String browserModel, String planningModel, String executionModel) {
        public ModelRequest(String endpoint, String model, String apiKey, Boolean clearApiKey, Long contextTokens,
            Integer maxOutputTokens, String childModel) {
            this(endpoint, model, apiKey, clearApiKey, contextTokens, maxOutputTokens, childModel, null, null, null);
        }
    }

    /**
     * 探测入参：两个字段都留空表示用已保存的端点与密钥。
     * 密钥只在这次请求里用一下，不落盘、不回传。
     */
    public record ModelsRequest(String endpoint, String apiKey) {
    }

    public record ModelsResponse(List<String> models) {
    }

    public record LocalModelsResponse(List<LocalModelService> services) {
    }
}
