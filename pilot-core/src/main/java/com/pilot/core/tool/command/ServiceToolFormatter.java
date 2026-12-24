package com.pilot.core.tool.command;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import lombok.Getter;

/**
 * 受管服务工具输出格式化与日志窗口读取协作器：负责 detect 建议、状态/列表/批量停止渲染，以及 tail 与 grep 日志分片扫描
 */
final class ServiceToolFormatter {

    private static final int MAX_LOG_SCAN_CHUNKS = 32; // tail 或 grep 模式最多顺序扫描的日志分片数

    @Getter
    private static class ScannedLogs {
        private final String taskId; // 服务对应的后台任务 ID
        private final long startOffset; // 扫描窗口起始偏移量
        private final long endOffset; // 扫描结束后的下一偏移量
        private final String raw; // 收集到的日志原文
        private final boolean eof; // 是否已读到日志末尾
        private final String error; // 读取失败原因（成功时为 null）

        private ScannedLogs(String taskId, long startOffset, long endOffset, String raw, boolean eof, String error) {
            this.taskId = taskId;
            this.startOffset = startOffset;
            this.endOffset = endOffset;
            this.raw = raw;
            this.eof = eof;
            this.error = error;
        }
    }

    private ServiceToolFormatter() {
    }

    // 把自动探测到的服务列表渲染成可读清单，附带推荐启动顺序和可直接复制的 manage_service 调用建议
    static String renderDetect(List<ProjectServiceDetector.DetectedService> services, String basePrefix) {
        if (services.isEmpty()) {
            return "未在工作区自动探测到可启动服务。可在 .pilot/settings.json 或 .pilot/settings.local.json 中配置 services 自定义启动项。";
        }

        // 如果有多个服务带启动顺序标记（例如依赖数据库/后端再起前端），先在顶部给出推荐顺序
        StringBuilder out = new StringBuilder("检测到 ").append(services.size()).append(" 个可启动服务：\n");
        List<String> orderedNames =
            services.stream().filter(svc -> svc.source() != null && svc.source().contains("启动顺序: #"))
                .map(ProjectServiceDetector.DetectedService::name).toList();
        if (orderedNames.size() >= 2) {
            out.append("推荐启动顺序: ").append(String.join(" -> ", orderedNames)).append('\n');
        }

        // 逐个渲染服务目录、启动命令、端口/就绪探测信息以及一键启动建议
        for (int i = 0; i < services.size(); i++) {
            ProjectServiceDetector.DetectedService svc = services.get(i);
            String workdir = rebaseWorkdir(basePrefix, svc.workdir());
            out.append(i + 1).append(". ").append(svc.name()).append(" [").append(svc.kind()).append("]\n   目录: ")
                .append(workdir).append("\n   命令: ").append(svc.command()).append('\n');
            out.append(svc.defaultPort() > 0 ? "   默认端口: " + svc.defaultPort() + " (portEnv=" + svc.portEnv() + ")\n"
                : "   端口环境变量: " + svc.portEnv() + "\n");
            appendIfNonBlank(out, "   就绪地址: ", svc.readyUrl());
            appendIfNonBlank(out, "   就绪日志: ", svc.readyPattern());
            out.append("   来源: ").append(svc.source()).append("\n   启动建议: ").append(buildStartSuggestion(svc, workdir))
                .append('\n');
        }
        return out.toString().stripTrailing();
    }

    // 读取服务日志并格式化输出：普通 offset 直接单次读取，开启 tail 或 grep 时走滑动窗口分片扫描
    static String readAndFormatLogs(ServiceHarness harness, String sessionId, String name, boolean tailMode,
        long startOffset, int limit, String grep) {
        if (!tailMode && grep == null) {
            ServiceHarness.ServiceLogs logs = harness.logs(sessionId, name, startOffset, limit);
            return logs.ok() ? formatLogsOutput(logs, "offset", null) : "ERROR: " + logs.error();
        }

        // grep 需要更大扫描窗口（至少 64 KiB）才能捞到足够的匹配行，扫完后再按 boundedLimit 裁切
        int boundedLimit = Math.max(1, Math.min(limit, ServiceHarness.MAX_LOG_LIMIT));
        int windowCap = grep != null ? Math.max(boundedLimit * 8, 65_536) : boundedLimit;
        long initialCursor = tailMode ? 0L : Math.max(0L, startOffset);
        ScannedLogs scanned =
            scanLogWindow(harness, sessionId, name, tailMode, initialCursor, windowCap, boundedLimit, grep == null);
        if (scanned.getError() != null) {
            return "ERROR: " + scanned.getError();
        }
        return formatLogsOutput(buildAssembledLogs(name, scanned, tailMode, initialCursor, boundedLimit, grep),
            tailMode ? "tail" : "offset", grep);
    }

    // 渲染批量停止所有受管服务后的结果摘要
    static String renderStopAll(List<ServiceHarness.ServiceInfo> stopped) {
        if (stopped.isEmpty()) {
            return "当前会话没有需要停止的受管服务。";
        }
        StringBuilder out = new StringBuilder("已停止当前会话的 ").append(stopped.size()).append(" 个受管服务：\n");
        stopped.forEach(i -> out.append("- ").append(i.name()).append(" (").append(i.taskId()).append(", ")
            .append(i.status()).append(")\n"));
        return out.toString().stripTrailing();
    }

    // 以制表符表格形式渲染当前会话的全部受管服务及其运行状态
    static String renderList(List<ServiceHarness.ServiceInfo> list) {
        if (list.isEmpty()) {
            return "当前会话没有受管服务。";
        }

        // 统计仍在活动中的服务数量（READY / RUNNING / STARTING），作为首行概览
        long active = list.stream()
            .filter(i -> i.status() == ServiceHarness.ServiceStatus.READY
                || i.status() == ServiceHarness.ServiceStatus.RUNNING
                || i.status() == ServiceHarness.ServiceStatus.STARTING)
            .count();
        StringBuilder out = new StringBuilder("共 ").append(list.size()).append(" 个受管服务，其中运行中 ").append(active)
            .append(" 个\n服务名\t状态\tPID\t端口\tURL\t任务ID\n");
        for (ServiceHarness.ServiceInfo i : list) {
            out.append(i.name()).append('\t').append(i.status()).append('\t').append(i.pid() == null ? "" : i.pid())
                .append('\t').append(i.port() == null ? "" : i.port()).append('\t')
                .append(i.url() == null ? "" : i.url()).append('\t').append(i.taskId()).append('\n');
        }
        return out.toString().stripTrailing();
    }

    // 渲染单次 start / stop / restart / status 操作的综合结果（含错误前缀、服务详情和失败尾部日志）
    static String renderOutcome(ServiceHarness.ServiceOutcome outcome) {
        StringBuilder out = new StringBuilder();
        if (!outcome.ok()) {
            out.append("ERROR: ").append(outcome.message());
        } else if (!outcome.message().isBlank()) {
            out.append(outcome.message());
        }
        appendServiceInfo(out, outcome.service(), outcome.message());
        if (outcome.logTail() != null && !outcome.logTail().isBlank()) {
            out.append("\n输出尾部:\n").append(outcome.logTail());
        }
        return out.toString();
    }

    // 追加单个受管服务的明细字段（端口、URL、命令、退出码与查看日志命令提示）
    private static void appendServiceInfo(StringBuilder out, ServiceHarness.ServiceInfo info, String outcomeMessage) {
        if (info == null) return;
        if (!out.isEmpty()) out.append('\n');

        // 先输出身份与运行状态核心字段，端口存在时顺带标出对应的环境变量名
        out.append("服务名: ").append(info.name()).append("\n状态: ").append(info.status()).append("\n任务ID: ")
            .append(info.taskId()).append('\n');
        if (info.pid() != null) out.append("PID: ").append(info.pid()).append('\n');
        if (info.port() != null) {
            String envSuffix = info.portEnv() != null && !info.portEnv().isBlank()
                ? " (" + info.portEnv() + "=" + info.port() + ")" : "";
            out.append("端口: ").append(info.port()).append(envSuffix).append('\n');
        }

        // 补充访问地址、工作目录、退出码与非重复详情，末尾附上快捷查看尾部日志的调用方式
        appendIfNonBlank(out, "URL: ", info.url());
        out.append("工作目录: ").append(info.workdir()).append("\n命令: ").append(info.command()).append('\n');
        appendIfNonBlank(out, "就绪检查: ", info.readyCheck());
        if (info.exitCode() != null) out.append("退出码: ").append(info.exitCode()).append('\n');
        if (info.detail() != null && !info.detail().isBlank() && !info.detail().equals(outcomeMessage)) {
            out.append("详情: ").append(info.detail()).append('\n');
        }
        out.append("日志: manage_service(action=\"logs\", name=\"").append(info.name()).append("\", tail=true)");
    }

    // 分片顺序读取服务日志（最多 32 片）：tail 模式滑动丢弃头部旧内容，始终只保留末尾 windowCap 字符
    private static ScannedLogs scanLogWindow(ServiceHarness harness, String sessionId, String name, boolean tailMode,
        long initialCursor, int windowCap, int boundedLimit, boolean stopAtLimit) {
        long cursor = initialCursor;
        long bufferStart = cursor;
        long endOffset = cursor;
        String taskId = "";
        boolean eof = true;
        boolean sawAny = false;
        StringBuilder buffer = new StringBuilder();

        // 逐片拉取直到读到 EOF、游标不再前进或非 tail 模式凑够所需字符数
        for (int i = 0; i < MAX_LOG_SCAN_CHUNKS; i++) {
            ServiceHarness.ServiceLogs chunk = harness.logs(sessionId, name, cursor, ServiceHarness.MAX_LOG_LIMIT);
            if (!chunk.ok()) return new ScannedLogs("", 0L, 0L, "", true, chunk.error());
            if (!sawAny) {
                taskId = chunk.taskId();
                bufferStart = chunk.offset();
                sawAny = true;
            }
            bufferStart += appendLogWindowChunk(buffer, chunk.text(), tailMode, windowCap);
            endOffset = chunk.nextOffset();
            eof = chunk.eof();
            if (eof || endOffset <= cursor) break;
            cursor = endOffset;
            if (!tailMode && stopAtLimit && buffer.length() >= boundedLimit) {
                eof = false;
                break;
            }
        }
        return new ScannedLogs(taskId, bufferStart, endOffset, buffer.toString(), eof, null);
    }

    // 向窗口缓冲区追加一片日志，tail 模式超限时裁掉头部并返回丢弃的字符数，用来同步推进 bufferStart
    private static int appendLogWindowChunk(StringBuilder buffer, String text, boolean tailMode, int windowCap) {
        if (text.isEmpty()) return 0;
        buffer.append(text);
        if (!tailMode || buffer.length() <= windowCap) return 0;
        int drop = buffer.length() - windowCap;
        buffer.delete(0, drop);
        return drop;
    }

    // 对扫描到的日志窗口执行 grep 过滤与长度裁切，组装最终返回给用户的 ServiceLogs
    private static ServiceHarness.ServiceLogs buildAssembledLogs(String name, ScannedLogs scanned, boolean tailMode,
        long initialCursor, int boundedLimit, String grep) {
        String raw = scanned.getRaw();
        boolean truncated = scanned.getStartOffset() > initialCursor;
        long reportedOffset = scanned.getStartOffset();
        String finalText = raw;

        // 有 grep 时先按关键字筛行再裁切；无 grep 时直接按 tail 或 offset 方向截取 boundedLimit
        if (grep != null) {
            String filtered = filterLogLines(raw, grep);
            if (filtered == null) {
                finalText = "（在最近 " + raw.length() + " 字符日志中未匹配到 \"" + grep + "\"）";
            } else if (filtered.length() > boundedLimit) {
                truncated = true;
                finalText = tailMode ? sliceTail(filtered, boundedLimit) : filtered.substring(0, boundedLimit);
            } else {
                finalText = filtered;
            }
        } else if (raw.length() > boundedLimit) {
            truncated = true;
            int cut = tailMode ? raw.length() - boundedLimit : 0;
            finalText = tailMode ? raw.substring(cut) : raw.substring(0, boundedLimit);
            reportedOffset += cut;
        }
        return new ServiceHarness.ServiceLogs(true, name, scanned.getTaskId(), reportedOffset, scanned.getEndOffset(),
            finalText, scanned.isEof(), truncated, "");
    }

    // 大小写不敏感筛选包含关键字的日志行，无匹配返回 null
    private static String filterLogLines(String raw, String grep) {
        String needle = grep.toLowerCase(Locale.ROOT);
        List<String> matched =
            Arrays.stream(raw.split("\n", -1)).filter(line -> line.toLowerCase(Locale.ROOT).contains(needle)).toList();
        return matched.isEmpty() ? null : String.join("\n", matched);
    }

    // 截取尾部最多 limit 字符，尽量对齐到完整换行边界，避免第一行被从中间腰斩
    private static String sliceTail(String text, int limit) {
        if (text.length() <= limit) {
            return text;
        }
        int start = text.length() - limit;
        int nl = text.indexOf('\n', start);
        return nl >= 0 && nl + 1 < text.length() && (text.length() - (nl + 1)) >= limit / 2 ? text.substring(nl + 1)
            : text.substring(start);
    }

    // 格式化服务日志输出文本，如日志里检测到嵌套沙箱拒绝，自动在顶部附上诊断提示
    private static String formatLogsOutput(ServiceHarness.ServiceLogs logs, String mode, String grep) {
        String hint = CommandToolSupport.nestedSandboxHint(logs.text(), null);
        StringBuilder out = new StringBuilder(hint.isEmpty() ? "" : hint + "\n");
        out.append("服务名: ").append(logs.name()).append("\n任务ID: ").append(logs.taskId()).append("\n模式: ").append(mode);
        if (grep != null) {
            out.append(" (grep=").append(grep).append(')');
        }
        return out.append("\noffset: ").append(logs.offset()).append("\nnextOffset: ").append(logs.nextOffset())
            .append("\neof: ").append(logs.eof()).append("\ntruncated: ").append(logs.truncated()).append("\n输出:\n")
            .append(logs.text()).toString();
    }

    // 把子目录探测得到的相对 workdir 拼回相对于工作区根的路径
    private static String rebaseWorkdir(String basePrefix, String detectedWorkdir) {
        if (basePrefix == null || basePrefix.isBlank()) {
            return detectedWorkdir == null || detectedWorkdir.isBlank() ? "." : detectedWorkdir;
        }
        return detectedWorkdir == null || detectedWorkdir.isBlank() || ".".equals(detectedWorkdir) ? basePrefix
            : basePrefix + "/" + detectedWorkdir;
    }

    // 生成可直接复制调用的 manage_service(action="start", ...) 建议串
    private static String buildStartSuggestion(ProjectServiceDetector.DetectedService svc, String workdir) {
        StringBuilder sb = new StringBuilder("manage_service(action=\"start\", name=\"")
            .append(escapeQuoted(svc.name())).append("\", command=\"").append(escapeQuoted(svc.command())).append('"');

        // 根目录和无默认端口时省略对应可选参数，保持建议串简洁，并默认带上 autoPort=true 防撞端口
        if (!".".equals(workdir)) {
            sb.append(", workdir=\"").append(escapeQuoted(workdir)).append('"');
        }
        if (svc.defaultPort() > 0) {
            sb.append(", port=").append(svc.defaultPort());
        }
        sb.append(", autoPort=true");
        appendQuotedArg(sb, "portEnv", svc.portEnv());
        appendQuotedArg(sb, "readyUrl", svc.readyUrl());
        appendQuotedArg(sb, "readyPattern", svc.readyPattern());
        return sb.append(')').toString();
    }

    private static void appendQuotedArg(StringBuilder sb, String key, String value) {
        if (value != null && !value.isBlank()) {
            sb.append(", ").append(key).append("=\"").append(escapeQuoted(value)).append('"');
        }
    }

    private static void appendIfNonBlank(StringBuilder out, String label, String value) {
        if (value != null && !value.isBlank()) {
            out.append(label).append(value).append('\n');
        }
    }

    private static String escapeQuoted(String text) {
        return text == null ? "" : text.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
