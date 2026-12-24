package com.pilot.server.ide.debug;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Pattern;

import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DebugModels.LaunchRequest;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

import lombok.Getter;
import tools.jackson.databind.JsonNode;

/**
 * Node.js V8 Inspector (CDP) 启动命令构建、连接探测、帧/属性解析与安全标识符校验辅助组件。
 */
final class NodeCdpSupport {

    private static final int MAX_CHILDREN = 100; // 单次属性展开上限
    private static final Set<String> LOCAL_SCOPES =
        Set.of("local", "block", "closure", "catch", "module", "script"); // 局部可见作用域类型集合
    private static final Pattern JS_IDENTIFIER = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*$"); // 安全 JS 变量标识符正则

    private NodeCdpSupport() {
    }

    @Getter
    static class CachedFrame {

        private final StackFrameInfo info; // 标准化栈帧信息
        private final List<String> scopeObjectIds; // 局部作用域 RemoteObject ID 列表
        private final String thisObjectId; // this 对象的 RemoteObject ID
        private final String thisClassName; // this 类名（用于过滤全局对象）
        private final String thisSummary; // this 展示摘要
        private final String thisType; // this 类型名

        CachedFrame(StackFrameInfo info, List<String> scopeObjectIds, String thisObjectId, String thisClassName,
            String thisSummary, String thisType) {
            this.info = info;
            this.scopeObjectIds = scopeObjectIds;
            this.thisObjectId = thisObjectId;
            this.thisClassName = thisClassName;
            this.thisSummary = thisSummary;
            this.thisType = thisType;
        }
    }

    /** 先让 Node 停在入口等调试器，脚本路径前后分别是运行时参数和脚本参数。 */
    static List<String> buildLaunchCommand(int port, Path resolvedScript, LaunchRequest req) {
        List<String> cmd =
            new ArrayList<>(List.of(HostOs.isWindows() ? "node.exe" : "node", "--inspect-brk=127.0.0.1:" + port));
        if (req.vmArgs() != null) {
            req.vmArgs().stream().filter(a -> a != null && !a.isBlank()).forEach(cmd::add);
        }
        cmd.add(DebugPathSupport.canonicalPath(resolvedScript).toString());
        if (req.args() != null) {
            req.args().stream().filter(a -> a != null).forEach(cmd::add);
        }
        return cmd;
    }

    static HttpClient newInspectorHttpClient() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3)).build();
    }

    /** 用调试端口查实际的 WebSocket 地址，不能只靠端口拼出完整地址。 */
    static String discoverWsUrl(String host, int port, int timeoutMs, Process proc, StringBuilder stderr) {
        HttpClient client = newInspectorHttpClient();
        return DebugProcessSupport.waitWithRetry("Node Inspector " + host + ":" + port, timeoutMs, proc, stderr, () -> {
            // 不同版本可用的发现地址不同，先查目标列表，再试简写地址。
            for (String ep : List.of("/json/list", "/json")) {
                HttpResponse<String> resp =
                    client.send(HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + ep))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) continue;
                JsonNode root = Jsons.readTree(resp.body());
                String url =
                    root.isArray() && !root.isEmpty() ? root.get(0).path("webSocketDebuggerUrl").asString("") : "";
                if (!url.isBlank()) return url;
            }
            return null;
        });
    }

    static boolean isSafeJsIdentifier(String name) {
        return name != null && JS_IDENTIFIER.matcher(name.strip()).matches();
    }

    /** 把一次暂停时的位置和变量引用一起记下来，展开时才向 Node 取变量内容。 */
    static List<CachedFrame> parseCallFrames(JsonNode array, Path workspaceRoot, Map<String, String> scriptsById) {
        if (!array.isArray()) {
            return List.of();
        }
        List<CachedFrame> out = new ArrayList<>(array.size());
        for (JsonNode cf : array) {
            String fn = cf.path("functionName").asString("");
            JsonNode loc = cf.path("location");
            String url = cf.path("url").asString("");
            // 帧里没带脚本地址时，从之前收到的脚本加载事件里补。
            url = url.isBlank() ? scriptsById.getOrDefault(loc.path("scriptId").asString(""), "") : url;
            Path resolved = DebugPathSupport.fromFileUrl(url);
            String rel = resolved == null ? null : DebugPathSupport.toRelativePath(workspaceRoot, resolved);
            StackFrameInfo info =
                new StackFrameInfo(cf.path("callFrameId").asString(""), fn.isBlank() ? "(anonymous)" : fn, "",
                    rel != null ? rel : url, loc.path("lineNumber").asInt(0) + 1, rel != null);
            // 每层作用域有自己的对象 ID，只保留需要在变量面板展示的那几类。
            List<String> scopeIds = new ArrayList<>();
            cf.path("scopeChain").forEach(s -> {
                String oid = s.path("object").path("objectId").asString("");
                if (LOCAL_SCOPES.contains(s.path("type").asString("")) && !oid.isEmpty()) {
                    scopeIds.add(oid);
                }
            });
            // this 不在普通的作用域列表里，单独保留它的引用和预览。
            JsonNode self = cf.path("this");
            out.add(new CachedFrame(info, List.copyOf(scopeIds), self.path("objectId").asString(null),
                self.path("className").asString(""), formatRemoteObject(self, false),
                self.path("type").asString("object")));
        }
        return List.copyOf(out);
    }

    /** 只展示带实际值的属性，限制一次展开的数量。 */
    static List<VariableInfo> parseProperties(JsonNode list) {
        if (!list.isArray()) {
            return List.of();
        }
        List<VariableInfo> out = new ArrayList<>();
        for (int i = 0; i < list.size() && out.size() < MAX_CHILDREN; i++) {
            JsonNode prop = list.get(i);
            String name = prop.path("name").asString("");
            // 跳过原型链和只有访问器的属性，这里不主动调用 getter。
            if (!name.isEmpty() && !"__proto__".equals(name) && !prop.path("value").isMissingNode()) {
                out.add(toVariableInfo(name, prop.path("value")));
            }
        }
        if (list.size() > MAX_CHILDREN) {
            out.add(
                new VariableInfo("...", "(" + (list.size() - MAX_CHILDREN) + " more properties)", "meta", null, false));
        }
        return List.copyOf(out);
    }

    /** 同一条控制台输出可能传了多个参数，字符串按原文显示。 */
    static String formatConsoleArgs(JsonNode args) {
        StringJoiner joiner = new StringJoiner(" ");
        args.forEach(arg -> joiner.add(formatRemoteObject(arg, true)));
        return joiner.toString();
    }

    /** 数组等对象优先展示具体子类型，函数即便有对象 ID 也不展开。 */
    static VariableInfo toVariableInfo(String name, JsonNode obj) {
        String sub = obj.path("subtype").asString("");
        String type = sub.isEmpty() ? obj.path("type").asString("unknown") : sub;
        String oid = obj.path("objectId").asString(null);
        boolean expandable = oid != null && !oid.isBlank() && !"function".equals(obj.path("type").asString());
        return new VariableInfo(name, formatRemoteObject(obj, false), type, expandable ? oid : null, expandable);
    }

    /** 变量面板要能区分字符串和数字，控制台则尽量保留打印时的原样。 */
    static String formatRemoteObject(JsonNode obj, boolean rawString) {
        String type = obj.path("type").asString("");
        // JavaScript 里没有赋值和明确赋了 null 是两种不同状态。
        if ("undefined".equals(type) || "null".equals(obj.path("subtype").asString(""))) {
            return "undefined".equals(type) ? "undefined" : "null";
        }
        if ("string".equals(type)) {
            String s = obj.path("value").asString("");
            return rawString ? s : "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
        }
        if ("number".equals(type) || "boolean".equals(type)) {
            return obj.path("description").asString(obj.path("value").asString(""));
        }
        // 对象没有简单值时优先用调试器给的说明，缺失才退到类名。
        String desc = obj.path("description").asString("");
        return desc.isBlank() ? obj.path("className").asString(type) : desc;
    }
}
