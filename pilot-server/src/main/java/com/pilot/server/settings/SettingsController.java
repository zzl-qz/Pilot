package com.pilot.server.settings;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import org.springframework.beans.factory.annotation.Autowired;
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

/**
 * 运行时设置接口：管理权限档位、沙箱、费用预算、工作流开关与模型配置。
 *
 * <p>变更立即生效并落盘，API Key 仅返回是否已配置与掩码，不回传明文。
 */
@RestController
@RequestMapping("/api/settings")
public class SettingsController {

    private final PermissionSettings permissions; // 权限档位与沙箱配置
    private final CompletionGateSettings completionGate; // 交付前完成校验开关
    private final ModelSettings models; // 模型端点、密钥与分层模型配置
    private final ModelCatalogService catalog; // 远端与本地可用模型探测服务
    private final AttachmentLimits attachmentLimits; // 附件上传配额配置
    private final VoiceLimits voiceLimits; // 语音输入配额配置
    private BudgetSettings budgetSettings; // 可选费用预算配置
    private WorkflowSettings workflowSettings; // 可选编码前计划审批配置

    public SettingsController(PermissionSettings permissions, CompletionGateSettings completionGate,
        ModelSettings models, ModelCatalogService catalog, AttachmentLimits attachmentLimits, VoiceLimits voiceLimits) {
        this.permissions = Checks.isNotNull(permissions, "PermissionSettings 不能为空");
        this.completionGate = Checks.isNotNull(completionGate, "CompletionGateSettings 不能为空");
        this.models = Checks.isNotNull(models, "ModelSettings 不能为空");
        this.catalog = Checks.isNotNull(catalog, "ModelCatalogService 不能为空");
        this.attachmentLimits = Checks.isNotNull(attachmentLimits, "AttachmentLimits 不能为空");
        this.voiceLimits = Checks.isNotNull(voiceLimits, "VoiceLimits 不能为空");
    }

    @Autowired(required = false)
    public void setBudgetSettings(BudgetSettings budgetSettings) {
        this.budgetSettings = budgetSettings;
    }

    @Autowired(required = false)
    public void setWorkflowSettings(WorkflowSettings workflowSettings) {
        this.workflowSettings = workflowSettings;
    }

    @GetMapping
    public SettingsResponse get() {
        return current();
    }

    /** 只接受已知的权限档位，输错时把可选项一起返回。 */
    @PutMapping("/permission-mode")
    public SettingsResponse updatePermissionMode(@RequestBody(required = false) PermissionRequest request) {
        String raw = Checks.isNotBlank(request == null ? null : request.mode(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "权限档位不能为空"));
        try {
            permissions.update(PermissionMode.valueOf(raw.toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "未知权限档位: " + request.mode() + "，可选: " + Arrays.toString(PermissionMode.values()));
        }
        return current();
    }

    @PutMapping("/completion-checks")
    public SettingsResponse updateCompletionChecks(@RequestBody(required = false) CompletionChecksRequest request) {
        Boolean enabled = Checks.isNotNull(request == null ? null : request.enabled(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled 不能为空"));
        completionGate.update(enabled);
        return current();
    }

    /** 区分用户明确关掉审批和请求压根没带这个开关。 */
    @PutMapping("/plan-approval")
    public SettingsResponse updatePlanApproval(@RequestBody(required = false) PlanApprovalRequest request) {
        Boolean enabled = Checks.isNotNull(request == null ? null : request.enabled(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled 不能为空"));
        Checks.isNotNull(workflowSettings,
            () -> new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "工作流配置未就绪"));
        workflowSettings.updatePlanApprovalBeforeEdit(enabled);
        return current();
    }

    /** 新页面可以选具体的沙箱模式，老页面仍能只传开关。 */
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
        // 有明确模式时前面已经返回，只有没选模式才按开关处理。
        Boolean enabled = Checks.isNotNull(request == null ? null : request.enabled(),
            () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "enabled 与 mode 至少提供一个"));
        permissions.updateSandboxEnabled(enabled);
        return current();
    }

    /** 单次费用和每日费用可以分开设，两个都没填时提示用户补一项。 */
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

    /** 修改模型配置：字段留空表示保持原值，保存后下一次模型调用即生效。 */
    @PutMapping("/model")
    public SettingsResponse updateModel(@RequestBody(required = false) ModelRequest request) {
        Checks.isNotNull(request, () -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        models.update(request.endpoint(), request.model(), request.apiKey(),
            Boolean.TRUE.equals(request.clearApiKey()));
        models.updateWindow(request.contextTokens(), request.maxOutputTokens());
        // 专用模型没随表单提交时保留原选择，防止改主模型时意外清空。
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

    /** 明确清除已保存的 API Key（幂等），落盘覆盖环境变量默认值，重启后不再自动回填。 */
    @DeleteMapping("/model/api-key")
    public SettingsResponse clearModelApiKey() {
        models.update(null, null, null, true);
        return current();
    }

    /** 服务端代发探测端点上的可用模型清单（只读、不落盘、不回传密钥）；上游失败映射 502。 */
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

    /** 每次保存后都返回当前生效的整套设置，方便页面刷新各项开关和限额。 */
    private SettingsResponse current() {
        ModelSettings.Snapshot snapshot = models.snapshot();
        // 没开启预算功能时也要给页面一个明确的关闭状态。
        BudgetSettings.Snapshot budget =
            budgetSettings == null ? BudgetSettings.Snapshot.DISABLED : budgetSettings.snapshot();
        // 模型密钥只告诉页面有没有配置和遮盖后的样子。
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

    /** Jackson 3 对缺失基本类型按 null 报错，故 clearApiKey 使用包装类型，缺省视为不清理。 */
    public record ModelRequest(String endpoint, String model, String apiKey, Boolean clearApiKey, Long contextTokens,
        Integer maxOutputTokens, String childModel, String browserModel, String planningModel, String executionModel) {
        public ModelRequest(String endpoint, String model, String apiKey, Boolean clearApiKey, Long contextTokens,
            Integer maxOutputTokens, String childModel) {
            this(endpoint, model, apiKey, clearApiKey, contextTokens, maxOutputTokens, childModel, null, null, null);
        }
    }

    /** 探测入参：端点与密钥留空时回退到已保存配置，仅当次使用不落盘。 */
    public record ModelsRequest(String endpoint, String apiKey) {
    }

    public record ModelsResponse(List<String> models) {
    }

    public record LocalModelsResponse(List<LocalModelService> services) {
    }
}
