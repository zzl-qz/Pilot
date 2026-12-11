package com.pilot.server.ide.debug;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.LaunchDebugRequest;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;

/** 调试适配器共享基础组件：有界控制台环形缓冲、线程安全事件分发与日志断点模板插值。 */
final class DebugAdapterSupport {
    private static final Logger LOG = LoggerFactory.getLogger(DebugAdapterSupport.class);

    private DebugAdapterSupport() {
    }

    static Path resolveDirectory(PathValidator validator, String rawDir) {
        if (rawDir == null || rawDir.isBlank()) {
            return validator.root();
        }
        Path dir = validator.resolve(rawDir.strip());
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("工作目录不存在或不是目录: " + rawDir);
        }
        return dir;
    }

    static String resolveValidatedClasspath(PathValidator validator, String rawClasspath) {
        if (rawClasspath == null || rawClasspath.isBlank()) {
            return validator.root().toString();
        }
        List<String> entries = new ArrayList<>();
        for (String part : rawClasspath.split(Pattern.quote(File.pathSeparator))) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                entries.add(validator.resolve(trimmed).toString());
            }
        }
        return entries.isEmpty() ? validator.root().toString() : String.join(File.pathSeparator, entries);
    }

    static Map<Path, String> validateBreakpointPaths(PathValidator validator,
        Map<String, List<BreakpointSpec>> initialBreakpoints) {
        if (initialBreakpoints == null || initialBreakpoints.isEmpty()) {
            return Map.of();
        }
        Map<Path, String> map = new LinkedHashMap<>();
        for (String rawPath : initialBreakpoints.keySet()) {
            Path resolved = validator.resolve(rawPath);
            map.put(resolved, validator.display(resolved));
        }
        return map;
    }

    static Map<String, List<BreakpointSpec>> groupAndValidateBreakpoints(PathValidator validator,
        List<BreakpointSpec> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, List<BreakpointSpec>> grouped = new LinkedHashMap<>();
        for (BreakpointSpec spec : raw) {
            if (spec == null || !spec.hasPath()) {
                continue;
            }
            Path resolved = validator.resolve(spec.path().strip());
            String rel = validator.display(resolved);
            grouped.computeIfAbsent(rel, k -> new ArrayList<>()).add(spec);
        }
        return grouped;
    }

    static List<String> resolveDapCommand(LaunchDebugRequest req) {
        if (req.dapCommand() != null && !req.dapCommand().isEmpty()) {
            List<String> cleaned = req.dapCommand().stream().filter(s -> s != null && !s.isBlank()).toList();
            if (!cleaned.isEmpty()) {
                return cleaned;
            }
        }
        if (req.command() != null && !req.command().isBlank()) {
            return ProcessSupport.shell(req.command().strip());
        }
        throw new IllegalArgumentException("DAP 模式必须提供 dapCommand 或 command");
    }

    /** 跨运行时日志断点插值：将模板中的 {@code {expr}} 交给求值回调并替换为文本。 */
    static String interpolateLogMessage(String template, Function<String, EvaluateResult> evaluator) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < template.length(); i++) {
            char ch = template.charAt(i);
            if (ch == '\\' && i + 1 < template.length()
                && (template.charAt(i + 1) == '{' || template.charAt(i + 1) == '}')) {
                out.append(template.charAt(++i));
            } else if (ch == '{') {
                int end = findClosingBrace(template, i + 1);
                if (end > i) {
                    EvaluateResult res = evaluator.apply(template.substring(i + 1, end).strip());
                    out.append(res.ok() ? unquoteText(res.value()) : "<error: " + res.error() + ">");
                    i = end;
                } else {
                    out.append(ch);
                }
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    private static int findClosingBrace(String text, int start) {
        char quote = 0;
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quote != 0) {
                if (ch == '\\') {
                    i++;
                } else if (ch == quote) {
                    quote = 0;
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == '}') {
                return i;
            }
        }
        return -1;
    }

    private static String unquoteText(String value) {
        if (value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value == null ? "null" : value;
    }

    /** 线程安全的有界控制台输出环形缓冲区。 */
    static final class ConsoleRingBuffer {
        private final int capacity;
        private final Deque<ConsoleEntry> entries = new ArrayDeque<>();
        private final AtomicLong sequence = new AtomicLong();

        ConsoleRingBuffer(int capacity) {
            this.capacity = Math.max(16, capacity);
        }

        synchronized ConsoleEntry append(String stream, String text) {
            ConsoleEntry entry = new ConsoleEntry(sequence.incrementAndGet(), System.currentTimeMillis(),
                stream == null ? "stdout" : stream, text == null ? "" : text);
            entries.addLast(entry);
            while (entries.size() > capacity) {
                entries.removeFirst();
            }
            return entry;
        }

        synchronized List<ConsoleEntry> tail(int limit) {
            int max = limit <= 0 ? 40 : Math.min(limit, capacity);
            return entries.stream().skip(Math.max(0L, entries.size() - max)).toList();
        }
    }

    /** 线程安全的调试事件分发器。 */
    static final class EventDispatcher {
        private final String debugId;
        private final AtomicLong sequence = new AtomicLong();
        private final CopyOnWriteArrayList<Consumer<DebugEvent>> listeners = new CopyOnWriteArrayList<>();

        EventDispatcher(String debugId) {
            this.debugId = debugId;
        }

        void addListener(Consumer<DebugEvent> listener) {
            if (listener != null) {
                listeners.addIfAbsent(listener);
            }
        }

        void removeListener(Consumer<DebugEvent> listener) {
            if (listener != null) {
                listeners.remove(listener);
            }
        }

        DebugEvent emit(String type, String reason, String threadId, StackFrameInfo location,
            Map<String, Object> payload) {
            DebugEvent event = new DebugEvent(sequence.incrementAndGet(), type, System.currentTimeMillis(), debugId,
                reason, threadId, location, payload == null ? Map.of() : payload);
            for (Consumer<DebugEvent> listener : listeners) {
                try {
                    listener.accept(event);
                } catch (RuntimeException e) {
                    LOG.debug("调试事件监听器执行异常 debugId={} type={}: {}", debugId, type, e.getMessage());
                }
            }
            return event;
        }
    }
}
