package com.pilot.server.model;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import org.springframework.stereotype.Component;

import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.model.ModelCapacity;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.server.config.EndpointSecurity;
import com.pilot.server.store.SettingsStore;

import lombok.extern.slf4j.Slf4j;

/**
 * 当前生效的模型配置（端点、模型名、API Key 与角色拆模覆盖）：
 * 优先级为库中持久化值高于 pilot.model.* 默认配置，API Key 对外仅暴露存在态与脱敏掩码。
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

        /** 切换子代理模型名时不继承主模型显式覆盖的窗口/输出上限，避免异构小模型触发输出超限 400 */
        public Snapshot withChildModel(String name) {
            return new Snapshot(endpoint, name, apiKey, null, null, childModel, browserModel, planningModel,
                executionModel);
        }

        /** 规划阶段生效模型：优先专用 planningModel，未配置时沿用主模型 */
        public String effectivePlanningModel() {
            return !Texts.isBlank(planningModel) ? planningModel.strip() : Copies.trimmed(model);
        }

        /** 执行阶段生效模型：优先轻量 executionModel，未配置时沿用主模型 */
        public String effectiveExecutionModel() {
            return !Texts.isBlank(executionModel) ? executionModel.strip() : Copies.trimmed(model);
        }

        /** 是否已启用规划与执行双模型分离调度 */
        public boolean hasDualModelRouting() {
            String plan = effectivePlanningModel();
            String exec = effectiveExecutionModel();
            return !plan.isBlank() && !exec.isBlank() && !plan.equals(exec);
        }

        /** 浏览器子代理模型解析顺序：browserModel -> childModel -> 主模型（空串） */
        public String effectiveBrowserModel() {
            if (!Texts.isBlank(browserModel)) {
                return browserModel.strip();
            }
            if (!Texts.isBlank(childModel)) {
                return childModel.strip();
            }
            return "";
        }

        public ModelCapacity capacity() {
            return ModelCapacity.forEndpoint(endpoint, model, contextTokens, maxOutputTokens);
        }

        public boolean hasApiKey() {
            return !Texts.isBlank(apiKey);
        }

        /** 端点是否指向本机回环服务（如 Ollama / LM Studio / llama.cpp，通常免密钥） */
        public boolean isLocalEndpoint() {
            if (Texts.isBlank(endpoint)) {
                return false;
            }
            try {
                String host = URI.create(endpoint.strip()).getHost();
                return BrowserCommand.isLoopbackHost(host) || "0.0.0.0".equals(host);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        /** 脱敏密钥掩码，仅用于界面提示，不可反推原值 */
        public String maskedApiKey() {
            if (!hasApiKey()) {
                return "";
            }
            String key = apiKey.strip();
            return key.length() <= 8 ? "••••"
                : key.substring(0, Math.min(6, key.length())) + "…" + key.substring(key.length() - 4);
        }

        /** 覆盖默认 toString，避免日志或异常堆栈误打印明文 API Key */
        @Override
        public String toString() {
            return "Snapshot[endpoint=" + endpoint + ", model=" + model + ", apiKey="
                + (hasApiKey() ? maskedApiKey() : "") + ", contextTokens=" + contextTokens + ", maxOutputTokens="
                + maxOutputTokens + ", childModel=" + childModel + ", browserModel=" + browserModel + "]";
        }
    }

    private final SettingsStore store; // 模型配置持久化存储
    private final List<String> options; // 配置文件提供的候选模型列表
    private final List<Consumer<Snapshot>> listeners = new CopyOnWriteArrayList<>(); // 配置变更监听器
    private volatile Snapshot current; // 当前生效的不可变配置快照
    private volatile String reviewModel = ""; // 独立代码审阅专用模型或预设名

    public ModelSettings(ModelProperties defaults, SettingsStore store) {
        Checks.isNotNull(defaults, "模型默认配置不能为空");
        this.store = Checks.isNotNull(store, "SettingsStore 不能为空");
        this.options = defaults.options();
        this.current = restore(defaults);
    }

    public void onChange(Consumer<Snapshot> listener) {
        Checks.isNotNull(listener, "配置变更监听器不能为空");
        listeners.add(listener);
    }

    public Snapshot snapshot() {
        return current;
    }

    /** 构造「获取可用模型」只读探测目标：入参留空回退已保存值，跨源切换端点时不沿用旧密钥 */
    public synchronized Snapshot probeTarget(String endpoint, String apiKey) {
        Snapshot before = current;
        String targetEndpoint = Texts.isBlank(endpoint) ? before.endpoint() : endpoint.strip();
        String targetKey = Texts.isBlank(apiKey)
            ? EndpointSecurity.sameOrigin(before.endpoint(), targetEndpoint) ? before.apiKey() : "" : apiKey.strip();
        requireHttpEndpoint(targetEndpoint);
        return new Snapshot(targetEndpoint, before.model(), targetKey, before.contextTokens(), before.maxOutputTokens(),
            before.childModel(), before.browserModel(), before.planningModel(), before.executionModel());
    }

    /** 界面下拉可选的默认候选模型列表 */
    public List<String> options() {
        return options;
    }

    /** 局部更新主模型配置：入参为 null 或空白表示保持原值 */
    public synchronized Snapshot update(String endpoint, String model, String apiKey) {
        return update(endpoint, model, apiKey, false);
    }

    /** 局部更新并原子落盘；clearApiKey 为 true 时明确清除已保存密钥 */
    public synchronized Snapshot update(String endpoint, String model, String apiKey, boolean clearApiKey) {
        Snapshot before = current;
        String nextEndpoint = Texts.isBlank(endpoint) ? before.endpoint() : endpoint.strip();
        String nextModel = Texts.isBlank(model) ? before.model() : model.strip();
        // 表单没填密钥时，只有同源地址能继续用旧值。
        String nextKey = clearApiKey ? "" : Texts.isBlank(apiKey)
            ? EndpointSecurity.sameOrigin(before.endpoint(), nextEndpoint) ? before.apiKey() : "" : apiKey.strip();
        requireHttpEndpoint(nextEndpoint);

        Snapshot next = new Snapshot(nextEndpoint, nextModel, nextKey, before.contextTokens(), before.maxOutputTokens(),
            before.childModel(), before.browserModel(), before.planningModel(), before.executionModel());
        // 先存成功再通知正在用模型的组件，避免它们提前读到没保存的设置。
        save(next);
        current = next;
        notifyChange(before, next, "模型配置已保存，后台能力验证暂未启动");
        log.info("模型配置已更新：model={} endpoint={} apiKey={}", next.model(), next.endpoint(),
            next.hasApiKey() ? "已配置" : "未配置");
        return next;
    }

    /** 更新上下文窗口与输出上限；留空保持原值，非正数恢复默认窗口 */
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

    /** 更新子代理模型名：空白清除，null 保持原值 */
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

    /** 更新浏览器子代理专用轻快模型：空白清除，null 保持原值 */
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

    /** 更新规划与执行阶段分离模型：空白清除，null 保持原值 */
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

    /** 返回独立代码审阅专用模型或预设名（未配置时为空串） */
    public String reviewModel() {
        return reviewModel;
    }

    /** 更新独立代码审阅专用模型：空白清除，null 保持原值 */
    public synchronized String updateReviewModel(String nextReviewModel) {
        if (nextReviewModel == null) {
            return reviewModel;
        }
        String trimmed = nextReviewModel.strip();
        reviewModel = trimmed;
        store.save(KEY_REVIEW, trimmed);
        return trimmed;
    }

    /** 原子切换整套模型配置（供多模型预设一键切换使用），统一落盘并触发能力刷新 */
    public synchronized Snapshot applySnapshot(Snapshot target) {
        Checks.isNotNull(target, "模型配置不能为空");
        String nextEndpoint = Copies.trimmed(target.endpoint());
        String nextModel = Checks.isNotBlank(target.model(), "模型名称不能为空");
        requireHttpEndpoint(nextEndpoint);

        String nextKey = Copies.trimmed(target.apiKey());
        // 预设里的非正数按未指定处理，不能把模型可用空间设成零。
        Long context = target.contextTokens() != null && target.contextTokens() > 0 ? target.contextTokens() : null;
        Integer output =
            target.maxOutputTokens() != null && target.maxOutputTokens() > 0 ? target.maxOutputTokens() : null;
        Snapshot before = current;
        Snapshot next = new Snapshot(nextEndpoint, nextModel, nextKey, context, output,
            Copies.trimmed(target.childModel()), Copies.trimmed(target.browserModel()),
            Copies.trimmed(target.planningModel()), Copies.trimmed(target.executionModel()));
        save(next);
        current = next;
        // 切模型的同时换掉容量限制，再让监听者开始验证新模型。
        ModelCapacity.activate(next.capacity());
        notifyChange(before, next, "模型预设已切换，后台能力验证暂未启动");
        log.info("模型配置已通过预设切换：model={} endpoint={} apiKey={}", next.model(), next.endpoint(),
            next.hasApiKey() ? "已配置" : "未配置");
        return next;
    }

    /** 单个监听者出错也不能拦住其他监听者收到已经保存的配置。 */
    private void notifyChange(Snapshot before, Snapshot next, String failureWarning) {
        if (next.equals(before)) {
            return;
        }
        for (Consumer<Snapshot> listener : listeners) {
            try {
                listener.accept(next);
            } catch (RuntimeException failure) {
                log.warn(failureWarning);
            }
        }
    }

    /** 要清除的选项也得写空值，否则重启后又会读到旧值。 */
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

    /** 启动时用户保存过的设置优先，没配过的连接信息才使用默认值。 */
    private Snapshot restore(ModelProperties defaults) {
        String endpoint = store.find(KEY_ENDPOINT).orElse(defaults.endpoint());
        String model = store.find(KEY_MODEL).orElse(defaults.model());
        String apiKey = store.find(KEY_API_KEY).orElse(defaults.apiKey());
        // 各阶段没指定独立模型时保留为空，由实际调用时决定用哪个模型。
        String child = store.find(KEY_CHILD).orElse("").strip();
        String browser = store.find(KEY_BROWSER).orElse("").strip();
        String planning = store.find(KEY_PLANNING).orElse("").strip();
        String execution = store.find(KEY_EXECUTION).orElse("").strip();
        reviewModel = store.find(KEY_REVIEW).orElse("").strip();

        Snapshot restored = new Snapshot(endpoint, model, apiKey == null ? "" : apiKey, number(store.find(KEY_CONTEXT)),
            integer(store.find(KEY_OUTPUT)), child, browser, planning, execution);
        // 第一轮任务就要用恢复后的容量，日志只记密钥有没有配置。
        ModelCapacity.activate(restored.capacity());
        log.info("模型配置：model={} endpoint={} apiKey={}", restored.model(), restored.endpoint(),
            restored.hasApiKey() ? "已配置" : "未配置（可在界面设置）");
        return restored;
    }

    /** 除了检查地址能否解析，还要排除云主机元数据地址和非 HTTP 协议。 */
    private static void requireHttpEndpoint(String endpoint) {
        Checks.isNotBlank(endpoint, "模型端点不能为空");
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("模型端点不是合法 URL：" + endpoint);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        Checks.isTrue(!EndpointSecurity.isCloudMetadataHost(uri.getHost()), "模型端点不能指向云元数据地址");
        Checks.isTrue("http".equals(scheme) || "https".equals(scheme), "模型端点必须是 http/https 地址：" + endpoint);
    }

    /** 空值、坏数据和非正数都按未设限制处理。 */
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
