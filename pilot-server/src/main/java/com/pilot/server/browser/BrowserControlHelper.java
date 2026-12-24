package com.pilot.server.browser;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 浏览器控制端点辅助：承载 SSE 镜像流心跳管理、指针/键盘/模拟/日志参数归一化与地址协议补全逻辑。
 */
final class BrowserControlHelper {

    /** SSE 心跳：空闲也要定期写，对端早已断开时下一次写失败才能把订阅清掉 */
    private static final ScheduledExecutorService HEARTBEAT = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "pilot-browser-mirror-heartbeat");
        thread.setDaemon(true);
        return thread;
    });
    private static final long HEARTBEAT_SECONDS = 15L; // SSE 心跳间隔（秒）
    private static final Set<String> VALID_COLOR_SCHEMES = Set.of("light", "dark", "no-preference"); // 合法配色偏好
    private static final Set<String> VALID_REDUCED_MOTIONS = Set.of("reduce", "no-preference"); // 合法动态减弱偏好
    private static final Pattern VALID_DEVICE_NAME = Pattern.compile("^[A-Za-z0-9 _.()+-]{1,64}$"); // 合法设备预设名
    private static final Pattern LOOPBACK_IPV4 = Pattern.compile("^127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$"); // 回环 IPv4

    private BrowserControlHelper() {
    }

    /** 建立浏览器镜像或纯状态 SSE 连接，并挂载心跳保活与断连清理回调 */
    static ResponseEntity<SseEmitter> openMirrorStream(BrowserControlService browser, String id, boolean capture) {
        if (!browser.mirrorEnabled()) {
            return ResponseEntity.noContent().build();
        }
        SseEmitter emitter = capture ? browser.subscribe(id) : browser.subscribeState(id);
        AtomicBoolean closed = new AtomicBoolean(false);
        AtomicReference<ScheduledFuture<?>> heartbeat = new AtomicReference<>();
        Object sendLock = browser.sendLock(emitter);

        // 页面刷新、折叠侧栏或关页都会让连接失效；属于正常生命周期，静默收尾
        Runnable close = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            ScheduledFuture<?> beat = heartbeat.get();
            if (beat != null) {
                beat.cancel(false);
            }
            browser.unsubscribe(id, emitter);
            try {
                emitter.complete();
            } catch (IllegalStateException ignored) {
                // 已经完成
            }
        };
        emitter.onCompletion(close);
        emitter.onTimeout(close);
        emitter.onError(error -> close.run());

        ScheduledFuture<?> scheduled = HEARTBEAT.scheduleAtFixedRate(() -> {
            if (closed.get()) {
                ScheduledFuture<?> current = heartbeat.get();
                if (current != null) {
                    current.cancel(false);
                }
                return;
            }
            try {
                // 心跳和浏览器画面共用同一条连接，发送时得共用一把锁。
                synchronized (sendLock) {
                    if (!closed.get()) {
                        emitter.send(SseEmitter.event().comment("ping"));
                    }
                }
            } catch (Exception error) {
                close.run();
            }
        }, HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        heartbeat.set(scheduled);
        // 如果页面在登记心跳前就关了，前面的清理拿不到任务，这里再取消。
        if (closed.get()) {
            scheduled.cancel(false);
        }
        return ResponseEntity.ok().header("Cache-Control", "no-cache").header("X-Accel-Buffering", "no").body(emitter);
    }

    /** 构造并裁剪鼠标指针动作参数 */
    static Map<String, Object> buildPointerArgs(Map<String, Object> body) {
        Map<String, Object> args = new LinkedHashMap<>();
        String action = normalizePointerAction(body.get("action"));
        args.put("action", action);
        String button = normalizePointerButton(action, body.get("button"));
        if (button != null) {
            args.put("button", button);
        }
        args.put("x", clamp(coord(body.get("x")), 0, 4096));
        args.put("y", clamp(coord(body.get("y")), 0, 4096));
        // 只有拖动才有终点，滚轮的增量和位置坐标用的范围也不同。
        if ("drag".equals(action)) {
            args.put("targetX", clamp(coord(body.get("targetX")), 0, 4096));
            args.put("targetY", clamp(coord(body.get("targetY")), 0, 4096));
        }
        args.put("deltaX", clamp(coord(body.get("deltaX")), -4000, 4000));
        args.put("deltaY", clamp(coord(body.get("deltaY")), -4000, 4000));
        return args;
    }

    /** 构造元素选取坐标参数 */
    static Map<String, Object> buildPickArgs(Map<String, Object> body) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("x", clamp(coord(body.get("x")), 0, 4096));
        args.put("y", clamp(coord(body.get("y")), 0, 4096));
        return args;
    }

    /** 构造视口缩放参数 */
    static Map<String, Object> buildResizeArgs(Map<String, Object> body) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("width", clamp(coord(body.get("width")), 280, 1920));
        args.put("height", clamp(coord(body.get("height")), 220, 1600));
        return args;
    }

    /** 构造控制台/网络日志查询与过滤参数 */
    static Map<String, Object> buildLogsArgs(Map<String, Object> body) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (body == null) return args;
        if (Boolean.TRUE.equals(body.get("clear"))) args.put("clear", true);
        putTrimmedText(args, body, "level", 32);
        if (Boolean.TRUE.equals(body.get("failedOnly"))) args.put("failedOnly", true);
        if (Boolean.TRUE.equals(body.get("includeBody"))) args.put("includeBody", true);
        putTrimmedText(args, body, "filter", 200);
        return args;
    }

    private static void putTrimmedText(Map<String, Object> args, Map<String, Object> body, String key, int maxLen) {
        Object raw = body.get(key);
        if (raw == null) return;
        String value = text(raw, maxLen).strip();
        if (value.isEmpty()) return;
        args.put(key, value);
    }

    /** 校验并填充媒体偏好、离线网络与设备模拟参数；返回 null 表示通过，否则返回中文错误原因 */
    static String fillEmulateArgs(Map<String, Object> body, Map<String, Object> args) {
        if (body == null) return "缺少模拟参数";
        // 每一项都可以不填，但填错了要指出具体是哪一项。
        String error = fillEnumEmulateArg(body, "colorScheme", VALID_COLOR_SCHEMES,
            "colorScheme 仅支持 light、dark 或 no-preference", args);
        if (error != null) return error;
        error = fillEnumEmulateArg(body, "reducedMotion", VALID_REDUCED_MOTIONS,
            "reducedMotion 仅支持 reduce 或 no-preference", args);
        if (error != null) return error;
        error = fillOfflineEmulateArg(body, args);
        if (error != null) return error;
        error = fillDeviceEmulateArg(body, args);
        if (error != null) return error;
        // 空字符串也会被略过，所以得在解析后再看有没有实际设置。
        if (args.isEmpty()) return "请至少指定一项模拟参数（colorScheme、reducedMotion、offline 或 device）";
        return null;
    }

    /** 没填就沿用当前设置，填了就只能用允许的选项。 */
    private static String fillEnumEmulateArg(Map<String, Object> body, String key, Set<String> allowed, String errorMsg,
        Map<String, Object> args) {
        Object raw = body.get(key);
        if (raw == null) return null;
        String value = String.valueOf(raw).strip().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) return null;
        if (!allowed.contains(value)) return errorMsg;
        args.put(key, value);
        return null;
    }

    /** 离线开关只收布尔值，不能把字符串 false 当成开启。 */
    private static String fillOfflineEmulateArg(Map<String, Object> body, Map<String, Object> args) {
        Object raw = body.get("offline");
        if (raw == null) return null;
        if (!(raw instanceof Boolean offline)) return "offline 必须为布尔值";
        args.put("offline", offline);
        return null;
    }

    /** 设备名先去掉首尾空白，再按允许的格式检查。 */
    private static String fillDeviceEmulateArg(Map<String, Object> body, Map<String, Object> args) {
        Object raw = body.get("device");
        if (raw == null) return null;
        String device = String.valueOf(raw).strip();
        if (device.isEmpty()) return null;
        if (!VALID_DEVICE_NAME.matcher(device).matches()) return "device 参数格式无效";
        args.put("device", device);
        return null;
    }

    /** 构造键盘输入参数（单键或整段文本） */
    static Map<String, Object> buildKeysArgs(Map<String, Object> body) {
        Map<String, Object> args = new LinkedHashMap<>();
        String key = text(body.get("key"), 40);
        if (!key.isEmpty()) {
            args.put("key", key);
        }
        String typed = text(body.get("text"), 2000);
        if (!typed.isEmpty()) {
            args.put("text", typed);
        }
        return args;
    }

    /** 归一化鼠标指针动作类型，未知值回落为 click */
    static String normalizePointerAction(Object value) {
        String action = value == null ? "click" : String.valueOf(value).strip().toLowerCase(Locale.ROOT);
        return switch (action) {
            case "wheel", "move", "click", "contextmenu", "dblclick", "drag" -> action;
            default -> "click";
        };
    }

    /** 归一化鼠标按键（右键菜单强制映射为 right） */
    static String normalizePointerButton(String action, Object rawButton) {
        if ("contextmenu".equals(action)) {
            return "right";
        }
        if (rawButton == null) {
            return null;
        }
        String button = String.valueOf(rawButton).strip().toLowerCase(Locale.ROOT);
        return switch (button) {
            case "right", "middle", "left" -> button;
            default -> null;
        };
    }

    /** 为地址栏简写补齐协议：本机回环补 http://，外网域名补 https:// */
    static String withScheme(String raw) {
        if (raw.regionMatches(true, 0, "http://", 0, 7) || raw.regionMatches(true, 0, "https://", 0, 8)) {
            return raw;
        }
        String host = extractHostLower(raw);
        boolean loopback = "localhost".equals(host) || host.endsWith(".localhost") || "::1".equals(host)
            || "[::1]".equals(host) || LOOPBACK_IPV4.matcher(host).matches();
        return (loopback ? "http://" : "https://") + raw;
    }

    static String tabId(Map<String, Object> body) {
        if (body == null || body.get("tabId") == null) {
            return "";
        }
        return text(body.get("tabId"), 128).strip();
    }

    static String browserSessionId(Map<String, Object> body) {
        if (body == null || body.get("browserSessionId") == null) {
            return "";
        }
        return String.valueOf(body.get("browserSessionId")).strip();
    }

    static String text(Object value, int max) {
        String result = value == null ? "" : String.valueOf(value);
        return result.length() > max ? result.substring(0, max) : result;
    }

    /** 给没写协议的地址补个前缀，方便单独取出主机名。 */
    private static String extractHostLower(String raw) {
        try {
            String parsed = URI.create("http://" + raw).getHost();
            if (parsed != null) {
                return parsed.toLowerCase(Locale.ROOT);
            }
        } catch (IllegalArgumentException ignored) {
            int cut = raw.indexOf('/');
            String authority = cut >= 0 ? raw.substring(0, cut) : raw;
            // IPv6 里也有冒号，要先看方括号，不能直接在冒号处切开。
            if (authority.startsWith("[")) {
                int end = authority.indexOf(']');
                return end > 1 ? authority.substring(1, end).toLowerCase(Locale.ROOT) : "";
            }
            int colon = authority.indexOf(':');
            return (colon >= 0 ? authority.substring(0, colon) : authority).toLowerCase(Locale.ROOT);
        }
        return "";
    }

    private static double coord(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 不是有限数时直接取下限，避免把无效坐标传给浏览器。 */
    private static double clamp(double value, double min, double max) {
        if (!Double.isFinite(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }
}
