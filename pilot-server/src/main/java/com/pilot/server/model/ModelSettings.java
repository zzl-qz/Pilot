package com.pilot.server.model;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.model.ModelCapacity;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 当前生效的模型配置（端点 / 模型名 / API Key）。
 *
 * <p>优先级：库中保存的值 &gt; 配置文件 {@code pilot.model.*}。
 * 通过 {@code PUT /api/settings/model} 修改后立即对下一次模型调用生效，重启仍然保留。
 *
 * <p>API Key 只写不读：对外只暴露 {@link Snapshot#hasApiKey()} 与掩码，
 * 避免浏览器或日志里出现明文密钥。
 */
@Component
@Slf4j
public class ModelSettings {
    private static final String KEY_ENDPOINT = "model.endpoint";
    private static final String KEY_MODEL = "model.name";
    private static final String KEY_API_KEY = "model.api-key";
    private static final String KEY_CONTEXT = "model.context-tokens";
    private static final String KEY_OUTPUT = "model.max-output-tokens";
    private static final String KEY_CHILD = "model.child-name";
    private static final String KEY_BROWSER = "model.browser-name";
    private static final String KEY_PLANNING = "model.planning-name";
    private static final String KEY_EXECUTION = "model.execution-name";
    private static final String KEY_REVIEW = "model.review-name";

    public record Snapshot(String endpoint, String model, String apiKey, Long contextTokens, Integer maxOutputTokens,
        String childModel, String browserModel, String planningModel, String executionModel) {
        public Snapshot {
            childModel = childModel == null ? "" : childModel.strip();
            browserModel = browserModel == null ? "" : browserModel.strip();
            planningModel = planningModel == null ? "" : planningModel.strip();
            executionModel = executionModel == null ? "" : executionModel.strip();
        }

        public Snapshot(String endpoint, String model, String apiKey, Long contextTokens, Integer maxOutputTokens,
            String childModel, String browserModel) {
            this(endpoint, model, apiKey, contextTokens, maxOutputTokens, childModel, browserModel, "", "");
        }

        public Snapshot(String endpoint, String model, String apiKey, Long contextTokens, Integer maxOutputTokens,
            String childModel) {
            this(endpoint, model, apiKey, contextTokens, maxOutputTokens, childModel, "", "", "");
        }

        public Snapshot(String endpoint, String model, String apiKey, Long contextTokens, Integer maxOutputTokens) {
            this(endpoint, model, apiKey, contextTokens, maxOutputTokens, "", "", "", "");
        }

        public Snapshot(String endpoint, String model, String apiKey) {
            this(endpoint, model, apiKey, null, null, "", "", "", "");
        }

        /** 切换子代理模型名时不盲目继承主模型显式覆盖的窗口/输出上限，避免异构小模型触发输出超限 400。 */
        public Snapshot withChildModel(String name) {
            return new Snapshot(endpoint, name, apiKey, null, null, childModel, browserModel, planningModel,
                executionModel);
        }

        /** 规划阶段生效模型：优先使用专用强推理 planningModel，未配置时沿用主模型。 */
        public String effectivePlanningModel() {
            return planningModel != null && !planningModel.isBlank() ? planningModel.strip() : Copies.trimmed(model);
        }

        /** 执行阶段生效模型：优先使用轻量 executionModel，未配置时沿用主模型。 */
        public String effectiveExecutionModel() {
            return executionModel != null && !executionModel.isBlank() ? executionModel.strip() : Copies.trimmed(model);
        }

        /** 是否已启用规划/执行双模型分离调度。 */
        public boolean hasDualModelRouting() {
            String plan = effectivePlanningModel();
            String exec = effectiveExecutionModel();
            return !plan.isBlank() && !exec.isBlank() && !plan.equals(exec);
        }

        /** 浏览器子代理模型解析顺序：专用轻快模型 {@code browserModel} → 通用 {@code childModel} → 主模型（空串）。 */
        public String effectiveBrowserModel() {
            if (browserModel != null && !browserModel.isBlank()) {
                return browserModel.strip();
            }
            if (childModel != null && !childModel.isBlank()) {
                return childModel.strip();
            }
            return "";
        }

        public ModelCapacity capacity() {
            return ModelCapacity.forEndpoint(endpoint, model, contextTokens, maxOutputTokens);
        }

        public boolean hasApiKey() {
            return apiKey != null && !apiKey.isBlank();
        }

        /** 端点是否指向本机回环服务（如 Ollama / LM Studio / llama.cpp，通常免密钥）。 */
        public boolean isLocalEndpoint() {
            if (endpoint == null || endpoint.isBlank()) {
                return false;
            }
            try {
                String host = URI.create(endpoint.strip()).getHost();
                return BrowserCommand.isLoopbackHost(host) || "0.0.0.0".equals(host);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        /** 只用于界面提示，不可反推原值。 */
        public String maskedApiKey() {
            if (!hasApiKey()) {
                return "";
            }
            String key = apiKey.strip();
            return key.length() <= 8 ? "••••"
                : key.substring(0, Math.min(6, key.length())) + "…" + key.substring(key.length() - 4);
        }

        /** 覆盖默认 record.toString()，避免日志或异常堆栈误打印明文 API Key。 */
        @Override
        public String toString() {
            return "Snapshot[endpoint=" + endpoint + ", model=" + model + ", apiKey="
                + (hasApiKey() ? maskedApiKey() : "") + ", contextTokens=" + contextTokens + ", maxOutputTokens="
                + maxOutputTokens + ", childModel=" + childModel + ", browserModel=" + browserModel + "]";
        }
    }

    private final SettingsStore store;
    private final List<String> options;
    private volatile Snapshot current;
    private volatile String reviewModel = "";
    private final List<Consumer<Snapshot>> listeners = new CopyOnWriteArrayList<>();

    public void onChange(Consumer<Snapshot> listener) {
        listeners.add(listener);
    }

    public ModelSettings(ModelProperties defaults, SettingsStore store) {
        this.store = store;
        this.options = defaults.options();
        this.current = restore(defaults);
    }

    public Snapshot snapshot() {
        return current;
    }

    /**
     * 「获取可用模型」的探测目标：入参留空时回退到已保存值（与 {@link #update} 同语义），
     * 只读、不落盘、不改当前配置。
     *
     * @throws IllegalArgumentException 回退后仍没有合法的 http(s) 端点
     */
    public synchronized Snapshot probeTarget(String endpoint, String apiKey) {
        Snapshot before = current;
        String targetEndpoint = blank(endpoint) ? before.endpoint() : endpoint.strip();
        String targetKey = blank(apiKey)
            ? EndpointSecurity.sameOrigin(before.endpoint(), targetEndpoint) ? before.apiKey() : "" : apiKey.strip();
        requireHttpEndpoint(targetEndpoint);
        return new Snapshot(targetEndpoint, before.model(), targetKey, before.contextTokens(), before.maxOutputTokens(),
            before.childModel(), before.browserModel(), before.planningModel(), before.executionModel());
    }

    /** 界面上可选的模型名（不含用户自己填的），供下拉列表使用。 */
    public List<String> options() {
        return options;
    }

    /**
     * 局部更新：入参为 null 或空白表示保持原值。
     *
     * @throws IllegalArgumentException 端点不是合法的 http(s) 地址
     */
    public synchronized Snapshot update(String endpoint, String model, String apiKey) {
        return update(endpoint, model, apiKey, false);
    }

    /**
     * 局部更新并落盘。
     *
     * @param clearApiKey true 表示明确清除已保存的密钥（优先于 {@code apiKey}）；
     *                    否则 {@code apiKey} 为空白时保留原值
     */
    public synchronized Snapshot update(String endpoint, String model, String apiKey, boolean clearApiKey) {
        Snapshot before = current;
        String nextEndpoint = blank(endpoint) ? before.endpoint() : endpoint.strip();
        String nextModel = blank(model) ? before.model() : model.strip();
        String nextKey = clearApiKey ? "" : blank(apiKey)
            ? EndpointSecurity.sameOrigin(before.endpoint(), nextEndpoint) ? before.apiKey() : "" : apiKey.strip();
        requireHttpEndpoint(nextEndpoint);

        Snapshot next = new Snapshot(nextEndpoint, nextModel, nextKey, before.contextTokens(), before.maxOutputTokens(),
            before.childModel(), before.browserModel(), before.planningModel(), before.executionModel());
        save(next);
        current = next;
        if (!next.equals(before)) {
            listeners.forEach(listener -> {
                try {
                    listener.accept(next);
                } catch (RuntimeException failure) {
                    log.warn("模型配置已保存，后台能力验证暂未启动");
                }
            });
        }
        log.info("模型配置已更新：model={} endpoint={} apiKey={}", next.model(), next.endpoint(),
            next.hasApiKey() ? "已配置" : "未配置");
        return next;
    }

    /** 留空或非正数表示恢复默认窗口；正数写入后，下一次请求按这个容量计算。 */
    public synchronized Snapshot updateWindow(Long contextTokens, Integer maxOutputTokens) {
        Snapshot before = current;
        Long context = contextTokens == null ? before.contextTokens() : contextTokens <= 0 ? null : contextTokens;
        Integer output =
            maxOutputTokens == null ? before.maxOutputTokens() : maxOutputTokens <= 0 ? null : maxOutputTokens;
        Snapshot next = new Snapshot(before.endpoint(), before.model(), before.apiKey(), context, output,
            before.childModel(), before.browserModel(), before.planningModel(), before.executionModel());
        save(next);
        current = next;
        ModelCapacity.activate(next.capacity());
        return next;
    }

    /** 空白表示清除子代理模型名。null 保持原值。不改主模型、密钥和窗口。 */
    public synchronized Snapshot updateChild(String childModel) {
        Snapshot before = current;
        String nextChild = childModel == null ? before.childModel() : childModel.strip();
        Snapshot next = new Snapshot(before.endpoint(), before.model(), before.apiKey(), before.contextTokens(),
            before.maxOutputTokens(), nextChild == null ? "" : nextChild, before.browserModel(), before.planningModel(),
            before.executionModel());
        save(next);
        current = next;
        return next;
    }

    /** 空白表示清除浏览器子代理专用轻快模型（回退到 childModel 或主模型）。null 保持原值。 */
    public synchronized Snapshot updateBrowserModel(String browserModel) {
        Snapshot before = current;
        String nextBrowser = browserModel == null ? before.browserModel() : browserModel.strip();
        Snapshot next = new Snapshot(before.endpoint(), before.model(), before.apiKey(), before.contextTokens(),
            before.maxOutputTokens(), before.childModel(), nextBrowser == null ? "" : nextBrowser,
            before.planningModel(), before.executionModel());
        save(next);
        current = next;
        return next;
    }

    /** 空白表示清除规划/执行分离模型（回退到主模型）。null 保持原值。 */
    public synchronized Snapshot updatePhaseModels(String planningModel, String executionModel) {
        Snapshot before = current;
        String nextPlanning = planningModel == null ? before.planningModel() : planningModel.strip();
        String nextExecution = executionModel == null ? before.executionModel() : executionModel.strip();
        Snapshot next = new Snapshot(before.endpoint(), before.model(), before.apiKey(), before.contextTokens(),
            before.maxOutputTokens(), before.childModel(), before.browserModel(), nextPlanning, nextExecution);
        save(next);
        current = next;
        return next;
    }

    /** 返回独立代码审阅专用模型或预设名（未配置时为空串）。示例：{@code String review = settings.reviewModel();} */
    public String reviewModel() {
        return reviewModel;
    }

    /** 空白表示清除独立代码审阅专用模型（回退到异构备用预设或主模型）。null 保持原值。示例：{@code settings.updateReviewModel("claude");} */
    public synchronized String updateReviewModel(String nextReviewModel) {
        if (nextReviewModel == null) {
            return reviewModel;
        }
        String trimmed = nextReviewModel.strip();
        reviewModel = trimmed;
        store.save(KEY_REVIEW, trimmed);
        return trimmed;
    }

    /** 原子切换整套模型配置（供多模型预设一键切换使用），统一落盘并触发能力刷新。 */
    public synchronized Snapshot applySnapshot(Snapshot target) {
        Checks.isNotNull(target, () -> new IllegalArgumentException("模型配置不能为空"));
        String nextEndpoint = Copies.trimmed(target.endpoint());
        String nextModel = Checks.isNotBlank(target.model(), () -> new IllegalArgumentException("模型名称不能为空"));
        requireHttpEndpoint(nextEndpoint);
        String nextKey = Copies.trimmed(target.apiKey());
        Long context = target.contextTokens() != null && target.contextTokens() > 0 ? target.contextTokens() : null;
        Integer output =
            target.maxOutputTokens() != null && target.maxOutputTokens() > 0 ? target.maxOutputTokens() : null;
        String child = Copies.trimmed(target.childModel());
        String browser = Copies.trimmed(target.browserModel());
        String planning = Copies.trimmed(target.planningModel());
        String execution = Copies.trimmed(target.executionModel());

        Snapshot before = current;
        Snapshot next =
            new Snapshot(nextEndpoint, nextModel, nextKey, context, output, child, browser, planning, execution);
        save(next);
        current = next;
        ModelCapacity.activate(next.capacity());
        if (!next.equals(before)) {
            listeners.forEach(listener -> {
                try {
                    listener.accept(next);
                } catch (RuntimeException failure) {
                    log.warn("模型预设已切换，后台能力验证暂未启动");
                }
            });
        }
        log.info("模型配置已通过预设切换：model={} endpoint={} apiKey={}", next.model(), next.endpoint(),
            next.hasApiKey() ? "已配置" : "未配置");
        return next;
    }

    private void save(Snapshot next) {
        Map<String, String> values = new LinkedHashMap<>();
        values.put(KEY_ENDPOINT, next.endpoint());
        values.put(KEY_MODEL, next.model());
        values.put(KEY_API_KEY, next.apiKey() == null ? "" : next.apiKey());
        values.put(KEY_CONTEXT, next.contextTokens() == null ? "" : Long.toString(next.contextTokens()));
        values.put(KEY_OUTPUT, next.maxOutputTokens() == null ? "" : Integer.toString(next.maxOutputTokens()));
        values.put(KEY_CHILD, next.childModel() == null ? "" : next.childModel());
        values.put(KEY_BROWSER, next.browserModel() == null ? "" : next.browserModel());
        values.put(KEY_PLANNING, next.planningModel() == null ? "" : next.planningModel());
        values.put(KEY_EXECUTION, next.executionModel() == null ? "" : next.executionModel());
        values.put(KEY_REVIEW, reviewModel == null ? "" : reviewModel);
        store.saveAll(values);
    }

    private Snapshot restore(ModelProperties defaults) {
        String endpoint = store.find(KEY_ENDPOINT).orElse(defaults.endpoint());
        String model = store.find(KEY_MODEL).orElse(defaults.model());
        String apiKey = store.find(KEY_API_KEY).orElse(defaults.apiKey());
        String child = store.find(KEY_CHILD).orElse("").strip();
        String browser = store.find(KEY_BROWSER).orElse("").strip();
        String planning = store.find(KEY_PLANNING).orElse("").strip();
        String execution = store.find(KEY_EXECUTION).orElse("").strip();
        reviewModel = store.find(KEY_REVIEW).orElse("").strip();
        Snapshot restored = new Snapshot(endpoint, model, apiKey == null ? "" : apiKey, number(store.find(KEY_CONTEXT)),
            integer(store.find(KEY_OUTPUT)), child, browser, planning, execution);
        ModelCapacity.activate(restored.capacity());
        log.info("模型配置：model={} endpoint={} apiKey={}", restored.model(), restored.endpoint(),
            restored.hasApiKey() ? "已配置" : "未配置（可在界面设置）");
        return restored;
    }

    private static void requireHttpEndpoint(String endpoint) {
        Checks.isNotBlank(endpoint, () -> new IllegalArgumentException("模型端点不能为空"));
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("模型端点不是合法 URL：" + endpoint);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        Checks.isTrue(!EndpointSecurity.isCloudMetadataHost(uri.getHost()),
            () -> new IllegalArgumentException("模型端点不能指向云元数据地址"));
        Checks.isTrue("http".equals(scheme) || "https".equals(scheme),
            () -> new IllegalArgumentException("模型端点必须是 http/https 地址：" + endpoint));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static Long number(Optional<String> text) {
        if (text.isEmpty() || text.get().isBlank()) {
            return null;
        }
        try {
            long value = Long.parseLong(text.get().strip());
            return value > 0 ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer integer(Optional<String> text) {
        Long value = number(text);
        if (value == null || value > Integer.MAX_VALUE) {
            return null;
        }
        return value.intValue();
    }
}
