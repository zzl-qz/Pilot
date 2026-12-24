package com.pilot.server.ide.debug;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.pilot.server.ide.debug.DebugAdapterSupport.EventDispatcher;
import com.pilot.server.ide.debug.DebugModels.BreakpointResult;
import com.pilot.server.ide.debug.DebugModels.BreakpointSpec;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;

/**
 * Node.js V8 Inspector (CDP) 断点注册表：负责按文件替换断点、解析 scriptParsed 后延迟绑定的位置并匹配命中日志断点。
 */
@Slf4j
class NodeBreakpointRegistry {

    private final ConcurrentHashMap<String, List<NodeBp>> breakpointsByPath = new ConcurrentHashMap<>(); // 按相对路径分组的断点
    private final ConcurrentHashMap<String, NodeBp> breakpointsByCdpId = new ConcurrentHashMap<>(); // 按 CDP ID 索引的断点

    /** 按文件替换全部行断点并通过 CDP 同步到 V8 Inspector */
    List<BreakpointResult> replaceBreakpoints(NodeCdpTransport transport, Path resolvedFile, String relativePath,
        List<BreakpointSpec> specs) {
        String normRel = relativePath.replace('\\', '/');
        // 按文件整组替换，传空列表时也得先把上次的断点删掉。
        clearPreviousBreakpoints(transport, normRel);

        List<NodeBp> created = new ArrayList<>();
        List<BreakpointResult> results = new ArrayList<>();
        String urlRegex = DebugPathSupport.buildJsUrlRegex(DebugPathSupport.canonicalPath(resolvedFile));
        for (BreakpointSpec spec : specs == null ? List.<BreakpointSpec>of() : specs) {
            if (spec.line() < 1 || !spec.isEnabled()) {
                results.add(new BreakpointResult("nbp-disabled-" + spec.line(), normRel, spec.line(), false,
                    spec.line() < 1 ? "无效行号" : "已禁用"));
                continue;
            }
            // 界面第一行传 1，Node 调试协议里第一行传 0。
            Map<String, Object> params =
                new LinkedHashMap<>(Map.of("lineNumber", spec.line() - 1, "urlRegex", urlRegex));
            if (spec.hasCondition()) {
                params.put("condition", spec.condition());
            }
            JsonNode res = transport.send("Debugger.setBreakpointByUrl", params);
            String cdpBpId = res.path("breakpointId").asString("");
            // 有了断点编号也未必已经找到脚本，收到实际位置才显示已验证。
            JsonNode locs = res.path("locations");
            boolean verified = locs.isArray() && !locs.isEmpty();
            int line = verified ? locs.get(0).path("lineNumber").asInt(spec.line() - 1) + 1 : spec.line();
            NodeBp bp = new NodeBp(cdpBpId, normRel, spec, new AtomicInteger(line), new AtomicBoolean(verified));
            created.add(bp);
            // 脚本晚些加载时，靠这个编号把新位置补回原断点。
            if (!cdpBpId.isEmpty()) {
                breakpointsByCdpId.put(cdpBpId, bp);
            }
            results.add(bp.toResult());
        }
        if (!created.isEmpty()) {
            breakpointsByPath.put(normRel, created);
        }
        return List.copyOf(results);
    }

    Map<String, List<BreakpointResult>> allBreakpoints() {
        Map<String, List<BreakpointResult>> out = new LinkedHashMap<>();
        breakpointsByPath.forEach((p, list) -> out.put(p, list.stream().map(NodeBp::toResult).toList()));
        return Map.copyOf(out);
    }

    /** 处理 Debugger.breakpointResolved 事件，更新实际绑定行号并推送验证事件 */
    void onBreakpointResolved(JsonNode params, EventDispatcher events) {
        NodeBp bp = breakpointsByCdpId.get(params.path("breakpointId").asString(""));
        if (bp == null || !bp.getVerified().compareAndSet(false, true)) return;
        int resolvedLine = params.path("location").path("lineNumber").asInt(bp.getLine().get() - 1) + 1;
        bp.getLine().set(resolvedLine);
        events.emit("breakpoint_verified", "script_parsed", null, null,
            Map.of("id", bp.getCdpId(), "path", bp.getRelativePath(), "line", resolvedLine, "verified", true));
    }

    /** 删掉旧断点时还要清除反查记录，防止迟到的事件更新过期位置。 */
    private void clearPreviousBreakpoints(NodeCdpTransport transport, String normRel) {
        List<NodeBp> prev = breakpointsByPath.remove(normRel);
        if (prev == null) return;
        for (NodeBp old : prev) {
            breakpointsByCdpId.remove(old.getCdpId());
            removeBreakpointQuietly(transport, old.getCdpId());
        }
    }

    private static void removeBreakpointQuietly(NodeCdpTransport transport, String cdpId) {
        try {
            transport.send("Debugger.removeBreakpoint", Map.of("breakpointId", cdpId));
        } catch (RuntimeException e) {
            log.debug("移除旧 Node 断点失败 {}: {}", cdpId, e.getMessage());
        }
    }

    List<NodeBp> findHitBreakpoints(List<String> hitIds) {
        return hitIds.stream().map(breakpointsByCdpId::get).filter(bp -> bp != null).toList();
    }

    @Getter
    static class NodeBp {

        private final String cdpId; // V8 返回的断点标识
        private final String relativePath; // 工作区相对路径
        private final BreakpointSpec spec; // 断点原始规约
        private final AtomicInteger line; // 已解析的实际行号
        private final AtomicBoolean verified; // 是否已成功绑定脚本位置

        NodeBp(String cdpId, String relativePath, BreakpointSpec spec, AtomicInteger line, AtomicBoolean verified) {
            this.cdpId = cdpId;
            this.relativePath = relativePath;
            this.spec = spec;
            this.line = line;
            this.verified = verified;
        }

        BreakpointResult toResult() {
            return new BreakpointResult(cdpId, relativePath, line.get(), verified.get(),
                verified.get() ? null : "等待脚本加载后自动绑定");
        }
    }
}
