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

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;
import com.pilot.server.ide.debug.DebugModels.ConsoleEntry;
import com.pilot.server.ide.debug.DebugModels.DebugEvent;
import com.pilot.server.ide.debug.DebugModels.EvaluateResult;
import com.pilot.server.ide.debug.DebugModels.LaunchDebugRequest;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;

import lombok.extern.slf4j.Slf4j;

/**
 * 调试适配器共享基础组件：路径/命令校验、日志断点插值、有界控制台环形缓冲与线程安全事件分发。
 */
@Slf4j
final class DebugAdapterSupport {

    private static final int MIN_CONSOLE_CAPACITY = 16; // 控制台环形缓冲最小容量
    private static final int DEFAULT_TAIL_LIMIT = 40; // 默认拉取近期输出行数

    private DebugAdapterSupport() {
    }

    static Path resolveDirectory(PathValidator validator, String rawDir) {
        if (rawDir == null || rawDir.isBlank()) {
            return validator.root();
        }
        Path dir = validator.resolve(rawDir.strip());
        Checks.isTrue(Files.isDirectory(dir), "工作目录不存在或不是目录: " + rawDir);
        return dir;
    }

    /** 类路径可能包含多个目录，按本机分隔符拆开后逐项核对工作区范围。 */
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

    /** 启动进程前一次查完所有断点路径，同时保留调试器和编辑器各自需要的写法。 */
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

    /** 按文件归拢断点，调试器设置断点时会整组替换这个文件的记录。 */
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
            // 先解析路径再分组，避免同一文件的几种写法把断点分成多组。
            Path resolved = validator.resolve(spec.path().strip());
            String rel = validator.display(resolved);
            grouped.computeIfAbsent(rel, k -> new ArrayList<>()).add(spec);
        }
        return grouped;
    }

    /** 首选已经分开的可执行文件和参数，收到整行命令时才交给系统命令行。 */
    static List<String> resolveDapCommand(LaunchDebugRequest req) {
        List<String> explicit = cleanCommandTokens(req.dapCommand());
        if (!explicit.isEmpty()) return explicit;
        if (req.command() != null && !req.command().isBlank()) return ProcessSupport.shell(req.command().strip());
        throw new IllegalArgumentException("DAP 模式必须提供 dapCommand 或 command");
    }

    private static List<String> cleanCommandTokens(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        List<String> cleaned = new ArrayList<>();
        for (String token : raw) {
            if (token == null || token.isBlank()) continue;
            cleaned.add(token);
        }
        return List.copyOf(cleaned);
    }

    /** 跨运行时日志断点插值：将模板中的 {expr} 交给求值回调并替换为文本 */
    static String interpolateLogMessage(String template, Function<String, EvaluateResult> evaluator) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < template.length(); i++) {
            char ch = template.charAt(i);
            // 转义过的大括号只显示原字符，不把里面的文字当表达式。
            if (isEscapedBrace(template, i)) {
                out.append(template.charAt(++i));
                continue;
            }
            int end = ch == '{' ? findClosingBrace(template, i + 1) : -1;
            if (end <= i) {
                out.append(ch);
                continue;
            }
            // 单个表达式算不出来就在原位显示原因，后面的日志仍然可以用。
            EvaluateResult res = evaluator.apply(template.substring(i + 1, end).strip());
            out.append(res.ok() ? unquoteText(res.value()) : "<error: " + res.error() + ">");
            i = end;
        }
        return out.toString();
    }

    private static boolean isEscapedBrace(String template, int index) {
        if (template.charAt(index) != '\\' || index + 1 >= template.length()) return false;
        char next = template.charAt(index + 1);
        return next == '{' || next == '}';
    }

    /** 找日志表达式的右括号，字符串里的右括号不能提前结束表达式。 */
    private static int findClosingBrace(String text, int start) {
        char quote = 0;
        for (int i = start; i < text.length(); i++) {
            char ch = text.charAt(i);
            // 跳过被转义的字符，防止把转义引号当成字符串结尾。
            if (quote != 0 && ch == '\\') {
                i++;
                continue;
            }
            if (quote != 0 && ch == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) continue;
            if (ch == '"' || ch == '\'') {
                quote = ch;
                continue;
            }
            if (ch == '}') return i;
        }
        return -1;
    }

    /** 求值返回的字符串可能自带双引号，嵌到日志里时去掉外面这一对。 */
    private static String unquoteText(String value) {
        if (value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value == null ? "null" : value;
    }

    /** 线程安全的有界控制台输出环形缓冲区 */
    static class ConsoleRingBuffer {

        private final int capacity; // 最大保留条数
        private final Deque<ConsoleEntry> entries = new ArrayDeque<>(); // 环形条目队列
        private final AtomicLong sequence = new AtomicLong(); // 递增序号生成器

        ConsoleRingBuffer(int capacity) {
            this.capacity = Math.max(MIN_CONSOLE_CAPACITY, capacity);
        }

        /** 每条输出都带递增序号，超过容量后只留最近一段。 */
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
            int max = limit <= 0 ? DEFAULT_TAIL_LIMIT : Math.min(limit, capacity);
            return entries.stream().skip(Math.max(0L, entries.size() - max)).toList();
        }
    }

    /** 线程安全的调试事件分发器 */
    static class EventDispatcher {

        private final String debugId; // 归属调试会话 ID
        private final AtomicLong sequence = new AtomicLong(); // 事件序号生成器
        private final CopyOnWriteArrayList<Consumer<DebugEvent>> listeners = new CopyOnWriteArrayList<>(); // 已注册监听器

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

        /** 同一个事件只分配一次序号，某个订阅者出错不影响其他订阅者。 */
        DebugEvent emit(String type, String reason, String threadId, StackFrameInfo location,
            Map<String, Object> payload) {
            DebugEvent event = new DebugEvent(sequence.incrementAndGet(), type, System.currentTimeMillis(), debugId,
                reason, threadId, location, payload == null ? Map.of() : payload);
            for (Consumer<DebugEvent> listener : listeners) {
                try {
                    listener.accept(event);
                } catch (RuntimeException e) {
                    log.debug("调试事件监听器执行异常 debugId={} type={}: {}", debugId, type, e.getMessage());
                }
            }
            return event;
        }
    }
}
