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
import java.util.regex.Pattern;

import com.pilot.kit.wire.Jsons;
import com.pilot.server.ide.debug.DebugModels.StackFrameInfo;
import com.pilot.server.ide.debug.DebugModels.VariableInfo;

import tools.jackson.databind.JsonNode;

/** Node.js V8 Inspector (CDP) 连接探测、帧/变量解析与安全标识符校验辅助组件。 */
final class NodeCdpSupport {
    private static final Set<String> LOCAL_SCOPES = Set.of("local", "block", "closure", "catch", "module", "script");
    private static final Pattern JS_IDENTIFIER = Pattern.compile("^[A-Za-z_$][A-Za-z0-9_$]*$");

    private NodeCdpSupport() {
    }

    record CachedFrame(StackFrameInfo info, List<String> scopeObjectIds, String thisObjectId, String thisClassName,
        String thisSummary, String thisType) {
    }

    static HttpClient newInspectorHttpClient() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(3)).build();
    }

    static String discoverWsUrl(String host, int port, int timeoutMs, Process proc, StringBuilder stderr) {
        HttpClient client = newInspectorHttpClient();
        return DebugAdapter.waitWithRetry("Node Inspector " + host + ":" + port, timeoutMs, proc, stderr, () -> {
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
            Path resolved = DebugAdapter.fromFileUrl(url);
            String rel = resolved == null ? null : DebugAdapter.toRelativePath(workspaceRoot, resolved);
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
