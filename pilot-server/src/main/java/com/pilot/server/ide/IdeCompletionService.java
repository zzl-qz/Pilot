package com.pilot.server.ide;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.pilot.core.message.Message;
import com.pilot.core.model.ModelClient;
import com.pilot.core.model.ModelProfile;
import com.pilot.core.model.ModelResponse;
import com.pilot.core.model.diagnostics.ModelRequestScope;
import com.pilot.kit.util.Copies;
import com.pilot.server.model.ModelClientProvider;
import com.pilot.server.model.ModelSettings;

import lombok.extern.slf4j.Slf4j;

/**
 * 低延迟 IDE 行内 AI Tab 补全服务（FIM）：裁剪前后文预算、64 条 / 30s LRU 缓存、
 * {@code toolsDisabled = true} 隔离作用域，并对未配置与模型故障优雅降级。
 */
@Service
@Slf4j
public class IdeCompletionService {
    static final int MAX_PREFIX_CHARS = 4_000;
    static final int MAX_SUFFIX_CHARS = 1_500;
    static final int CACHE_PREFIX_KEY_CHARS = 256;
    static final int CACHE_SUFFIX_KEY_CHARS = 128;
    static final int CACHE_MAX_ENTRIES = 64;
    static final long CACHE_TTL_MS = 30_000L;
    static final int DEFAULT_MAX_LINES = 12;
    static final int MAX_LINES_LIMIT = 24;
    static final int MAX_COMPLETION_CHARS = 1_500;
    private static final int MAX_META_CHARS = 260;
    private static final int OVERLAP_WINDOW_CHARS = 256;

    static final String STATUS_OK = "ok";
    static final String STATUS_EMPTY = "empty";
    static final String STATUS_UNCONFIGURED = "unconfigured";
    static final String STATUS_ERROR = "error";

    private static final String SYSTEM_PROMPT = """
        You are a low-latency inline code completion engine (Fill-In-the-Middle).
        Output ONLY the exact raw code to insert at the cursor between <PREFIX> and <SUFFIX>.
        Rules:
        - Output raw code only: NO markdown code fences (```), NO prose, NO explanations.
        - Never repeat text already present at the end of <PREFIX> or the start of <SUFFIX>.
        - Match the surrounding indentation, naming style, and syntax.
        - Keep completions concise within the requested line budget.
        - If no completion is appropriate, output an empty string.""";

    private final ModelClient modelClient;
    private final ModelSettings modelSettings;
    private final Clock clock;
    private final Map<CacheKey, CacheEntry> cache = new LinkedHashMap<>(CACHE_MAX_ENTRIES + 1, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<CacheKey, CacheEntry> eldest) {
            return size() > CACHE_MAX_ENTRIES;
        }
    };

    public record CompletionRequest(String workspace, String path, String language, String prefix, String suffix,
        Integer cursorLine, Integer cursorColumn, Integer maxLines, String model) {
    }

    public record CompletionResponse(String completion, String model, boolean cached, long latencyMs, String status) {
    }

    private record CacheKey(String model, String path, String prefixTail, String suffixHead, int maxLines) {
    }

    private record CacheEntry(String completion, String model, long createdAtMs) {
    }

    private record ResolvedClient(ModelClient client, String modelName) {
    }

    @Autowired
    public IdeCompletionService(ModelClient modelClient, ModelSettings modelSettings) {
        this(modelClient, modelSettings, Clock.systemUTC());
    }

    IdeCompletionService(ModelClient modelClient, ModelSettings modelSettings, Clock clock) {
        this.modelClient = modelClient;
        this.modelSettings = modelSettings;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /** 执行一次低延迟 FIM 行内补全；未配置或模型故障均返回结构化降级结果而非抛出 500。 */
    public CompletionResponse complete(String sessionId, CompletionRequest request) {
        long startNanos = System.nanoTime();
        if (request == null) {
            return new CompletionResponse("", "", false, elapsedMs(startNanos), STATUS_EMPTY);
        }
        String rawPrefix = normalizeNewlines(request.prefix());
        String rawSuffix = normalizeNewlines(request.suffix());
        if (rawPrefix.isBlank() && rawSuffix.isBlank()) {
            return new CompletionResponse("", "", false, elapsedMs(startNanos), STATUS_EMPTY);
        }
        ResolvedClient resolved =
            resolveClient(modelSettings == null ? null : modelSettings.snapshot(), request.model());
        if (resolved == null) {
            return new CompletionResponse("", "", false, elapsedMs(startNanos), STATUS_UNCONFIGURED);
        }

        String path = sanitizeMeta(request.path()).replace('\\', '/');
        String language = sanitizeMeta(request.language());
        String prefix = tail(rawPrefix, MAX_PREFIX_CHARS);
        String suffix = head(rawSuffix, MAX_SUFFIX_CHARS);
        int maxLines = clampMaxLines(request.maxLines());

        CacheKey key = new CacheKey(resolved.modelName(), path, tail(prefix, CACHE_PREFIX_KEY_CHARS),
            head(suffix, CACHE_SUFFIX_KEY_CHARS), maxLines);
        CacheEntry cached = lookupCache(key);
        if (cached != null) {
            return new CompletionResponse(cached.completion(), cached.model(), true, elapsedMs(startNanos), STATUS_OK);
        }

        List<Message> messages = List.of(Message.system(SYSTEM_PROMPT),
            Message.user(buildUserPrompt(request, path, language, prefix, suffix, maxLines)));
        try {
            ModelResponse response = ModelRequestScope.within("ide-complete", "ide:complete:" + path, true,
                Copies.trimmed(sessionId), "", "", () -> resolved.client().chat(messages, List.of()));
            String completion =
                sanitizeCompletion(response == null ? "" : response.content(), prefix, suffix, maxLines);
            String effectiveModel = resolveModelName(resolved.client(), resolved.modelName());
            synchronized (cache) {
                cache.put(key, new CacheEntry(completion, effectiveModel, clock.millis()));
            }
            return new CompletionResponse(completion, effectiveModel, false, elapsedMs(startNanos), STATUS_OK);
        } catch (RuntimeException failure) {
            log.debug("IDE Tab 补全模型调用失败（已降级静默返回）：path={} reason={}", path, failure.getMessage());
            return new CompletionResponse("", resolved.modelName(), false, elapsedMs(startNanos), STATUS_ERROR);
        }
    }

    /** 后处理补全文本：去 Markdown 代码围栏、去首尾与上下文重复片段、限制最大行数与最大字符数。 */
    static String sanitizeCompletion(String raw, String prefix, String suffix) {
        return sanitizeCompletion(raw, prefix, suffix, DEFAULT_MAX_LINES);
    }

    static String sanitizeCompletion(String raw, String prefix, String suffix, int maxLines) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String text = stripCodeFences(normalizeNewlines(raw));
        text = trimPrefixOverlap(text, normalizeNewlines(prefix));
        text = trimSuffixOverlap(text, normalizeNewlines(suffix));
        text = clampOutput(text, clampMaxLines(maxLines));
        return text.isBlank() ? "" : text;
    }

    private ResolvedClient resolveClient(ModelSettings.Snapshot snapshot, String requestedModel) {
        if (modelClient == null || (snapshot != null && !isConfigured(snapshot))) {
            return null;
        }
        String mainModel = snapshot == null ? "" : Copies.trimmed(snapshot.model());
        String override = sanitizeMeta(requestedModel);
        String preferred = override;
        if (preferred.isEmpty() && snapshot != null) {
            String execModel = snapshot.effectiveExecutionModel();
            if (!execModel.isBlank() && !execModel.equals(mainModel)) {
                preferred = execModel;
            } else if (!snapshot.childModel().isBlank()) {
                preferred = snapshot.childModel();
            } else {
                preferred = execModel;
            }
        }
        ModelClient target;
        if (modelClient instanceof ModelClientProvider provider) {
            target = !preferred.isBlank() && !preferred.equals(mainModel) ? provider.forRunModel(preferred)
                : provider.forRun();
        } else {
            target = modelClient;
        }
        return new ResolvedClient(target, resolveModelName(target, preferred));
    }

    private static boolean isConfigured(ModelSettings.Snapshot snapshot) {
        String endpoint = Copies.trimmed(snapshot.endpoint());
        String model = snapshot.effectiveExecutionModel();
        return !endpoint.isEmpty() && !model.isEmpty() && (snapshot.hasApiKey() || snapshot.isLocalEndpoint());
    }

    private static String resolveModelName(ModelClient client, String fallback) {
        try {
            ModelProfile profile = client.profile();
            if (profile != null && profile.model() != null && !profile.model().isBlank()) {
                return profile.model().strip();
            }
        } catch (RuntimeException failure) {
            log.debug("读取补全模型 profile 失败，回退配置模型名：{}", failure.getMessage());
        }
        return Copies.trimmed(fallback);
    }

    private CacheEntry lookupCache(CacheKey key) {
        synchronized (cache) {
            CacheEntry entry = cache.get(key);
            if (entry == null) {
                return null;
            }
            if (clock.millis() - entry.createdAtMs() > CACHE_TTL_MS) {
                cache.remove(key);
                return null;
            }
            return entry;
        }
    }

    private static String buildUserPrompt(CompletionRequest request, String path, String language, String prefix,
        String suffix, int maxLines) {
        StringBuilder sb = new StringBuilder(prefix.length() + suffix.length() + 192);
        if (!path.isEmpty()) {
            sb.append("File: ").append(path).append('\n');
        }
        if (!language.isEmpty()) {
            sb.append("Language: ").append(language).append('\n');
        }
        if (request.cursorLine() != null && request.cursorLine() > 0) {
            sb.append("Cursor: line ").append(request.cursorLine());
            if (request.cursorColumn() != null && request.cursorColumn() > 0) {
                sb.append(", column ").append(request.cursorColumn());
            }
            sb.append('\n');
        }
        sb.append("Max lines: ").append(maxLines).append("\n\n");
        sb.append("<PREFIX>").append(prefix).append("</PREFIX>\n");
        sb.append("<SUFFIX>").append(suffix).append("</SUFFIX>\n");
        sb.append("Insert code between <PREFIX> and <SUFFIX>:");
        return sb.toString();
    }

    private static String stripCodeFences(String text) {
        String leading = text.stripLeading();
        if (!leading.startsWith("```")) {
            return text;
        }
        int firstNewline = leading.indexOf('\n');
        String body = firstNewline >= 0 ? leading.substring(firstNewline + 1) : leading.substring(3);
        String trailing = body.stripTrailing();
        if (!trailing.endsWith("```")) {
            return body;
        }
        trailing = trailing.substring(0, trailing.length() - 3);
        return trailing.endsWith("\n") ? trailing.substring(0, trailing.length() - 1) : trailing;
    }

    private static String trimPrefixOverlap(String completion, String prefix) {
        if (completion.isEmpty() || prefix.isEmpty()) {
            return completion;
        }
        String prefixTail = tail(prefix, OVERLAP_WINDOW_CHARS);
        for (int len = Math.min(completion.length(), prefixTail.length()); len >= 1; len--) {
            String candidate = completion.substring(0, len);
            if (!prefixTail.endsWith(candidate)) {
                continue;
            }
            if (len == 1) {
                char ch = candidate.charAt(0);
                if (ch == ' ' || ch == '\t') {
                    return completion.substring(1);
                }
                continue;
            }
            if (!isClosingDelimitersOnly(candidate)) {
                return completion.substring(len);
            }
        }
        return completion;
    }

    private static String trimSuffixOverlap(String completion, String suffix) {
        if (completion.isEmpty() || suffix.isEmpty()) {
            return completion;
        }
        String suffixHead = head(suffix, OVERLAP_WINDOW_CHARS);
        for (int len = Math.min(completion.length(), suffixHead.length()); len >= 1; len--) {
            String candidate = suffixHead.substring(0, len);
            if (!completion.endsWith(candidate)) {
                continue;
            }
            if (len == 1 && isIdentChar(candidate.charAt(0))) {
                continue;
            }
            if (len < suffixHead.length() && isIdentChar(suffixHead.charAt(len - 1))
                && isIdentChar(suffixHead.charAt(len))) {
                continue;
            }
            return completion.substring(0, completion.length() - len);
        }
        return completion;
    }

    private static String clampOutput(String text, int maxLines) {
        String limited = text;
        int newlines = 0;
        for (int i = 0; i < limited.length(); i++) {
            if (limited.charAt(i) == '\n' && ++newlines >= maxLines) {
                limited = limited.substring(0, i);
                break;
            }
        }
        return limited.length() > MAX_COMPLETION_CHARS ? limited.substring(0, MAX_COMPLETION_CHARS) : limited;
    }

    private static int clampMaxLines(Integer requested) {
        return requested == null ? DEFAULT_MAX_LINES : Math.clamp(requested, 1, MAX_LINES_LIMIT);
    }

    private static boolean isClosingDelimitersOnly(String text) {
        return !text.isEmpty() && text.chars().allMatch(c -> c == ')' || c == ']' || c == '}');
    }

    private static boolean isIdentChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '$';
    }

    private static String normalizeNewlines(String value) {
        return value == null || value.isEmpty() ? "" : value.replace("\r\n", "\n").replace('\r', '\n');
    }

    private static String sanitizeMeta(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String cleaned = value.replace('\r', ' ').replace('\n', ' ').strip();
        return cleaned.length() > MAX_META_CHARS ? cleaned.substring(0, MAX_META_CHARS) : cleaned;
    }

    private static String tail(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(text.length() - maxChars);
    }

    private static String head(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }
}
