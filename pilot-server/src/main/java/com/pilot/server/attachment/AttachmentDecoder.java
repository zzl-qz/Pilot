package com.pilot.server.attachment;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.pilot.core.util.ImageFiles;
import com.pilot.kit.util.Checks;

import lombok.Getter;

/**
 * 附件入站载荷预检与解码器：在单次扫描中完成编码长度与字节预算校验、Base64 解码、图片归一化及文本嗅探。
 */
final class AttachmentDecoder {

    private static final Set<String> IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/webp", "image/gif"); // 走多模态通道的常见图片 MIME
    private static final Set<String> TEXT_TYPES =
        Set.of("application/json", "application/xml", "application/yaml", "application/x-yaml",
            "application/javascript", "application/typescript", "application/sql", "application/x-sh"); // 按文本内联的应用 MIME
    private static final Set<String> CODE_SUFFIXES = Set.of(".java", ".kt", ".kts", ".md", ".txt", ".json", ".xml",
        ".yml", ".yaml", ".properties", ".gradle", ".sql", ".js", ".mjs", ".ts", ".tsx", ".jsx", ".css", ".html",
        ".vue", ".svelte", ".py", ".go", ".rs", ".c", ".h", ".cpp", ".hpp", ".cs", ".rb", ".php", ".sh", ".bat", ".ps1",
        ".toml", ".ini", ".cfg", ".conf", ".log", ".diff", ".patch", ".pom"); // 直接视为文本内联的代码/配置扩展名

    private AttachmentDecoder() {
    }

    /** 预检并解码完成的待落盘附件 */
    @Getter
    static class PendingAttachment {

        private final String displayName; // 展示用原始文件名
        private final String storedName; // 归一化后用于落盘的文件名（图片转码时扩展名可能变化）
        private final String mime; // 归一化后的 MIME 类型
        private final byte[] bytes; // 解码并归一化后的最终字节
        private final boolean inlineText; // 是否可直接作为文本内联进消息正文

        PendingAttachment(String displayName, String storedName, String mime, byte[] bytes, boolean inlineText) {
            this.displayName = displayName;
            this.storedName = storedName;
            this.mime = mime;
            this.bytes = bytes;
            this.inlineText = inlineText;
        }
    }

    /** 预检通过、已去除空白与 data URL 前缀的待解码条目 */
    @Getter
    private static class EncodedAttachment {

        private final AttachmentService.Inbound item; // 原始入站附件
        private final String raw; // 紧凑纯 Base64 字符串

        private EncodedAttachment(AttachmentService.Inbound item, String raw) {
            this.item = item;
            this.raw = raw;
        }
    }

    /** Base64 载荷单次扫描统计 */
    @Getter
    private static class Base64Scan {

        private final int nonWhitespace; // 非空白字符总数（含 '=' 填充）
        private final int symbols; // 有效数据字符数（不含 '=' 填充）
        private final boolean hasWhitespace; // 载荷中是否夹杂空白字符

        private Base64Scan(int nonWhitespace, int symbols, boolean hasWhitespace) {
            this.nonWhitespace = nonWhitespace;
            this.symbols = symbols;
            this.hasWhitespace = hasWhitespace;
        }
    }

    static boolean isImageMime(String mime) {
        return IMAGE_TYPES.contains(mime);
    }

    /** 没报具体类型的文件也按文件名推断，和后面解码用同一套规则。 */
    static long countImages(List<AttachmentService.Inbound> inbound) {
        return inbound.stream()
            .filter(item -> item != null && IMAGE_TYPES.contains(resolveMime(item.mimeType(), item.name()))).count();
    }

    /** 整批预检通过后再统一解码与图片归一化，确保任意异常均在落盘前原子拒绝 */
    static List<PendingAttachment> decodeBatch(List<AttachmentService.Inbound> inbound, AttachmentLimits limits) {
        List<EncodedAttachment> encoded = preflight(inbound, limits);
        List<PendingAttachment> pending = new ArrayList<>(encoded.size());
        for (EncodedAttachment encodedItem : encoded) {
            pending.add(decodeSingle(encodedItem, limits));
        }
        return pending;
    }

    /** 图片可能会转格式，保存时用新后缀，界面仍显示原名。 */
    private static PendingAttachment decodeSingle(EncodedAttachment encodedItem, AttachmentLimits limits) {
        AttachmentService.Inbound item = encodedItem.getItem();
        byte[] bytes = Base64.getDecoder().decode(encodedItem.getRaw());
        String mime = resolveMime(item.mimeType(), item.name());
        if (!IMAGE_TYPES.contains(mime)) {
            return new PendingAttachment(item.name(), item.name(), mime, bytes, isInlineText(bytes, mime, item.name()));
        }
        // 先确认图片能完整解开，再用处理后的大小和类型保存。
        ImageFiles.Normalization norm = ImageFiles.normalize(bytes, ImageFiles.DEFAULT_MAX_DIMENSION,
            ImageFiles.DEFAULT_TARGET_BYTES, limits.maxFileBytes());
        Checks.isTrue(norm.ok(), () -> new IllegalArgumentException(
            "附件「" + item.name() + "」图片数据已损坏、不完整或并非有效图片（" + norm.reason() + "），无法添加"));
        String storedName = ImageFiles.replaceExtension(item.name(), norm.extension());
        return new PendingAttachment(item.name(), storedName, norm.mimeType(), norm.bytes(),
            isInlineText(norm.bytes(), norm.mimeType(), item.name()));
    }

    /** 整批预检通过后才分配解码字节；在单次扫描内校验编码长度、单文件字节上限与请求总字节上限，避免先分配超大内存再拒绝 */
    private static List<EncodedAttachment> preflight(List<AttachmentService.Inbound> inbound, AttachmentLimits limits) {
        List<EncodedAttachment> encoded = new ArrayList<>(inbound.size());
        long maxTotalEncoded = limits.maxTotalEncodedChars(inbound.size());
        long totalEncoded = 0;
        long totalBytes = 0;
        for (AttachmentService.Inbound item : inbound) {
            Checks.isTrue(item != null && item.dataBase64() != null, "附件缺少文件内容");
            String raw = item.dataBase64();
            Checks.isTrue(raw.length() <= limits.maxEncodedFileChars(),
                () -> new IllegalArgumentException("附件「" + item.name() + "」超过单文件编码长度预算"));
            totalEncoded += raw.length();
            Checks.isTrue(totalEncoded <= maxTotalEncoded,
                () -> new IllegalArgumentException("附件总大小超过单条消息上限（" + humanBytes(limits.maxTotalBytes()) + "）"));

            // 裁剪首尾空白并剥离合法的 data:*;base64, 前缀
            int start = 0;
            int end = raw.length();
            while (start < end && Character.isWhitespace(raw.charAt(start))) {
                start++;
            }
            while (end > start && Character.isWhitespace(raw.charAt(end - 1))) {
                end--;
            }
            Checks.isTrue(start < end, () -> new IllegalArgumentException("附件「" + item.name() + "」内容为空"));
            start = stripDataUrlPrefix(raw, start, end, item.name());

            // 单次扫描 Base64 字符集与填充，并在解码分配前按字节估算拦截超限文件
            Base64Scan scan = scanBase64Payload(raw, start, end, item.name());
            long estimatedBytes = scan.getSymbols() * 6L / 8L;
            Checks.isTrue(estimatedBytes > 0, () -> new IllegalArgumentException("附件「" + item.name() + "」是空文件，无法添加"));
            Checks.isTrue(estimatedBytes <= limits.maxFileBytes(), () -> new IllegalArgumentException(
                "附件「" + item.name() + "」超过单文件上限（" + humanBytes(limits.maxFileBytes()) + "）"));
            totalBytes += estimatedBytes;
            Checks.isTrue(totalBytes <= limits.maxTotalBytes(),
                () -> new IllegalArgumentException("附件总大小超过单条消息上限（" + humanBytes(limits.maxTotalBytes()) + "）"));

            encoded.add(new EncodedAttachment(item, extractCleanBase64(raw, start, end, scan)));
        }
        return encoded;
    }

    /** 只有 data URL 才跳过逗号前的声明，普通 Base64 从原位置开始读。 */
    private static int stripDataUrlPrefix(String raw, int start, int end, String name) {
        if (!raw.regionMatches(start, "data:", 0, 5)) return start;
        int comma = raw.indexOf(',', start);
        Checks.isTrue(comma >= 0 && comma < end && raw.substring(start, comma).endsWith(";base64"),
            () -> new IllegalArgumentException("附件「" + name + "」不是合法的 base64 data URL"));
        return comma + 1;
    }

    /** 解码前先算清有多少个有效字符，换行和末尾的等号要分开算。 */
    private static Base64Scan scanBase64Payload(String raw, int start, int end, String name) {
        String invalidMessage = "附件「" + name + "」不是合法的 base64";
        int nonWhitespace = 0;
        int padding = 0;
        boolean hasWhitespace = false;
        for (int index = start; index < end; index++) {
            char ch = raw.charAt(index);
            if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n') {
                hasWhitespace = true;
                continue;
            }
            // 等号只用来补齐最后一组，最多两个。
            if (ch == '=') {
                padding++;
                Checks.isTrue(padding <= 2, invalidMessage);
                nonWhitespace++;
                continue;
            }
            // 已经读到等号，后面就不该再有数据。
            Checks.isTrue(padding == 0, invalidMessage);
            Checks.isTrue(
                ch >= 'A' && ch <= 'Z' || ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '+' || ch == '/',
                invalidMessage);
            nonWhitespace++;
        }
        // 最后一组可以省掉等号，但只剩一个字符拼不出一个字节。
        int symbols = nonWhitespace - padding;
        Checks.isTrue(symbols % 4 != 1 && (padding == 0 || nonWhitespace % 4 == 0), invalidMessage);
        return new Base64Scan(nonWhitespace, symbols, hasWhitespace);
    }

    /** 没有换行和空格时，直接取出原文里的数据段。 */
    private static String extractCleanBase64(String raw, int start, int end, Base64Scan scan) {
        if (!scan.isHasWhitespace()) {
            return start == 0 && end == raw.length() ? raw : raw.substring(start, end);
        }
        StringBuilder compact = new StringBuilder(scan.getNonWhitespace());
        for (int index = start; index < end; index++) {
            char ch = raw.charAt(index);
            if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') {
                compact.append(ch);
            }
        }
        return compact.toString();
    }

    /** 先看上传方有没有给出具体类型，通用的二进制类型还得看文件名。 */
    static String resolveMime(String mime, String name) {
        if (mime != null && !mime.isBlank() && !"application/octet-stream".equalsIgnoreCase(mime.strip())) {
            String declared = mime.strip().toLowerCase(Locale.ROOT);
            // 浏览器/系统可能给 image/jpg、image/pjpeg、image/x-png；统一到多模态支持的类型，
            // 否则同一张图在客户端算图片、在服务端算文件，图片位置数对不上
            return switch (declared) {
                case "image/jpg", "image/pjpeg" -> "image/jpeg";
                case "image/x-png" -> "image/png";
                case "image/x-webp" -> "image/webp";
                default -> declared;
            };
        }
        // 只有上传时没说具体类型，才看扩展名猜文件内容。
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        if (lower.endsWith(".json")) {
            return "application/json";
        }
        if (lower.endsWith(".md")) {
            return "text/markdown";
        }
        return CODE_SUFFIXES.stream().anyMatch(lower::endsWith) ? "text/plain" : "application/octet-stream";
    }

    /** 判断能否安全地当文本内联：先看声明的类型和扩展名，未知类型再按内容嗅探；嗅探失败按二进制处理 */
    static boolean isInlineText(byte[] bytes, String mime, String name) {
        // 显式声明的图片一律按二进制走多模态；SVG 本身是 XML 文本除外
        if ("image/svg+xml".equals(mime)) {
            return true;
        }
        if (mime.startsWith("image/")) {
            return false;
        }
        if (mime.startsWith("text/") || TEXT_TYPES.contains(mime)) {
            return true;
        }
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (CODE_SUFFIXES.stream().anyMatch(lower::endsWith)) {
            return true;
        }
        return looksLikeText(bytes);
    }

    /** 不确定是不是文本时，宁可留作附件，也别把乱码拼进消息。 */
    private static boolean looksLikeText(byte[] bytes) {
        for (byte b : bytes) {
            if (b == 0) {
                return false;
            }
        }
        // 解码失败就放弃，能解码还要看控制字符是不是太多。
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            long control = text.chars().filter(ch -> ch < 0x09 || (ch > 0x0D && ch < 0x20)).count();
            return control * 10 <= Math.max(1, text.length());
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    /** 字节数的展示口径，与前端 formatBytes 一致：KB 取整、MB 保留一位小数 */
    static String humanBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return Math.round(bytes / 1024.0) + " KB";
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
