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

    static String discoverWsUrl(String host, int port, int timeoutMs, Process proc, StringBuilder stderr) {
        HttpClient client = newInspectorHttpClient();
        return DebugProcessSupport.waitWithRetry("Node Inspector " + host + ":" + port, timeoutMs, proc, stderr, () -> {
            for (String ep : List.of("/json/list", "/json")) {
                HttpResponse<String> resp =
                    client.send(HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + ep))
                        .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 200) {
                    JsonNode root = Jsons.readTree(resp.body());
                    String url =
                        root.isArray() && !root.isEmpty() ? root.get(0).path("webSocketDebuggerUrl").asString("") : "";
                    if (!url.isBlank()) {
                        return url;
                    }
                }
            }
            return null;
        });
    }

    static boolean isSafeJsIdentifier(String name) {
        return name != null && JS_IDENTIFIER.matcher(name.strip()).matches();
    }

    static List<CachedFrame> parseCallFrames(JsonNode array, Path workspaceRoot, Map<String, String> scriptsById) {
        if (!array.isArray()) {
            return List.of();
        }
        List<CachedFrame> out = new ArrayList<>(array.size());
        for (JsonNode cf : array) {
            String fn = cf.path("functionName").asString("");
            JsonNode loc = cf.path("location");
            String url = cf.path("url").asString("");
            url = url.isBlank() ? scriptsById.getOrDefault(loc.path("scriptId").asString(""), "") : url;
            Path resolved = DebugPathSupport.fromFileUrl(url);
            String rel = resolved == null ? null : DebugPathSupport.toRelativePath(workspaceRoot, resolved);
            StackFrameInfo info =
                new StackFrameInfo(cf.path("callFrameId").asString(""), fn.isBlank() ? "(anonymous)" : fn, "",
                    rel != null ? rel : url, loc.path("lineNumber").asInt(0) + 1, rel != null);
            List<String> scopeIds = new ArrayList<>();
            cf.path("scopeChain").forEach(s -> {
                String oid = s.path("object").path("objectId").asString("");
                if (LOCAL_SCOPES.contains(s.path("type").asString("")) && !oid.isEmpty()) {
                    scopeIds.add(oid);
                }
            });
            JsonNode self = cf.path("this");
            out.add(new CachedFrame(info, List.copyOf(scopeIds), self.path("objectId").asString(null),
                self.path("className").asString(""), formatRemoteObject(self, false),
                self.path("type").asString("object")));
        }
        return List.copyOf(out);
    }

    static List<VariableInfo> parseProperties(JsonNode list) {
        if (!list.isArray()) {
            return List.of();
        }
        List<VariableInfo> out = new ArrayList<>();
        for (int i = 0; i < list.size() && out.size() < MAX_CHILDREN; i++) {
            JsonNode prop = list.get(i);
            String name = prop.path("name").asString("");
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

    static String formatConsoleArgs(JsonNode args) {
        StringJoiner joiner = new StringJoiner(" ");
        args.forEach(arg -> joiner.add(formatRemoteObject(arg, true)));
        return joiner.toString();
    }

    static VariableInfo toVariableInfo(String name, JsonNode obj) {
        String sub = obj.path("subtype").asString("");
        String type = sub.isEmpty() ? obj.path("type").asString("unknown") : sub;
        String oid = obj.path("objectId").asString(null);
        boolean expandable = oid != null && !oid.isBlank() && !"function".equals(obj.path("type").asString());
        return new VariableInfo(name, formatRemoteObject(obj, false), type, expandable ? oid : null, expandable);
    }

    static String formatRemoteObject(JsonNode obj, boolean rawString) {
        String type = obj.path("type").asString("");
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
        String desc = obj.path("description").asString("");
        return desc.isBlank() ? obj.path("className").asString(type) : desc;
    }
}
