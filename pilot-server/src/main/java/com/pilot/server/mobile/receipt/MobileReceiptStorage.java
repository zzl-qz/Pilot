package com.pilot.server.mobile.receipt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.server.mobile.receipt.MobileReceiptStore.Receipt;
import com.pilot.server.mobile.receipt.MobileReceiptStore.Rejected;
import com.pilot.server.mobile.receipt.MobileReceiptStore.Rejection;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.Setter;

/**
 * 移动回执文件存储与 HMAC 签名协作者：负责安全状态文件（state.json）、回执原子读写以及请求令牌验签。
 */
class MobileReceiptStorage {

    private static final String STATE_FILE = "state.json"; // 持久化签名密钥与单调时间下限的文件名
    private static final String ATOMIC_REPLACE_ERROR = "数据目录不支持原子替换，已保留旧回执；请改用支持原子移动的本地磁盘";
    private static final Pattern HEX_64_PATTERN = Pattern.compile("[a-f0-9]{64}"); // 64 位小写十六进制设备或密钥格式
    private static final Pattern TOKEN_REGEX = Pattern.compile(MobileReceiptStore.TOKEN_PATTERN); // 回执令牌格式
    private static final Pattern RECEIPT_FILE_PATTERN = Pattern.compile("[a-f0-9]{64}\\.json"); // 回执文件名格式
    private static final SecureRandom RANDOM = new SecureRandom(); // 生成签名密钥的安全随机源

    private final Path directory; // 回执文件落盘目录
    private final ObjectMapper mapper; // JSON 编解码器

    MobileReceiptStorage(Path directory, ObjectMapper mapper) {
        this.directory = Checks.isNotNull(directory, "directory 不能为空");
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
    }

    /** 加载已有安全状态文件；首次初始化时生成随机签名密钥并持久化时间下限 */
    State loadOrCreateState(long initialFloor) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve(STATE_FILE);
        if (Files.exists(file)) {
            State loaded = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), State.class);
            Checks.isTrue(loaded != null && loaded.getKey() != null && HEX_64_PATTERN.matcher(loaded.getKey()).matches()
                && loaded.getFloor() >= 0, () -> new IOException("回执安全状态损坏，停止接收新写操作"));
            return loaded;
        }
        // 已有回执文件时不得重新生成签名密钥
        Checks.isTrue(listReceiptFiles().isEmpty(), () -> new IOException("回执安全状态缺失，请恢复完整数据目录"));
        byte[] key = new byte[32];
        RANDOM.nextBytes(key);
        State created = new State(HexFormat.of().formatHex(key), Math.max(0L, initialFloor));
        saveState(created);
        return created;
    }

    /** 原子落盘更新后的安全状态（含最新单调时间下限） */
    void saveState(State state) throws IOException {
        writeAtomic(directory.resolve(STATE_FILE), state);
    }

    /** 列出回执目录中的全部业务回执文件 */
    List<Path> listReceiptFiles() throws IOException {
        try (var entries = Files.list(directory)) {
            return entries.filter(p -> RECEIPT_FILE_PATTERN.matcher(p.getFileName().toString()).matches()).toList();
        }
    }

    /** 计算指定请求标识对应的落盘文件路径 */
    Path receiptPath(String id) {
        return directory.resolve(digest(id.getBytes(StandardCharsets.UTF_8)) + ".json");
    }

    /** 读取并校验单份持久回执文件 */
    Receipt readReceipt(Path file) throws IOException {
        Receipt receipt = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), Receipt.class);
        Checks.isTrue(receipt != null && receipt.fingerprint() != null && receipt.contentType() != null
            && receipt.body() != null && receipt.status() >= 0 && receipt.status() <= 599,
            () -> new IOException("回执损坏，不能重做原操作"));
        return receipt;
    }

    /** 原子落盘单份回执文件 */
    void writeReceipt(Path file, Receipt receipt) throws IOException {
        writeAtomic(file, receipt);
    }

    /** 使用持久化密钥对设备标识与未签名令牌计算 HMAC-SHA256 */
    String sign(String hexKey, String peer, String unsigned) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(hexKey), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((peer + ":" + unsigned).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 校验完整请求标识（peer:token）格式与常量时间 HMAC 签名，并返回拆分后的 [peer, token] */
    String[] verifyAndSplit(String hexKey, String id) {
        String[] parts = id == null ? new String[0] : id.split(":", 2);
        Checks.isTrue(parts.length == 2 && HEX_64_PATTERN.matcher(parts[0]).matches()
            && TOKEN_REGEX.matcher(parts[1]).matches(), () -> new Rejected(Rejection.INVALID_REQUEST_ID));
        String token = parts[1];
        int separator = token.lastIndexOf('.');
        String unsigned = token.substring(0, separator);
        byte[] expected = sign(hexKey, parts[0], unsigned).getBytes(StandardCharsets.US_ASCII);
        byte[] actual = token.substring(separator + 1).getBytes(StandardCharsets.US_ASCII);
        Checks.isTrue(MessageDigest.isEqual(expected, actual), () -> new Rejected(Rejection.INVALID_REQUEST_TOKEN));
        return parts;
    }

    static void validatePeer(String peer) {
        Checks.isTrue(peer != null && HEX_64_PATTERN.matcher(peer).matches(),
            () -> new Rejected(Rejection.INVALID_DEVICE));
    }

    static void validateToken(String token) {
        Checks.isTrue(token != null && TOKEN_REGEX.matcher(token).matches(),
            () -> new Rejected(Rejection.INVALID_REQUEST_ID));
    }

    /** 请求标识的第二段是过期时间，前后两段用点分隔。 */
    static long parseExpiry(String token) {
        int firstDot = token.indexOf('.');
        int secondDot = token.indexOf('.', firstDot + 1);
        return Long.parseLong(token.substring(firstDot + 1, secondDot));
    }

    static String digest(byte[] bytes) {
        return Sha256.hex(bytes);
    }

    /** 回执必须整份落盘，不能让重试请求碰到只写了一半的文件。 */
    private void writeAtomic(Path file, Object value) throws IOException {
        byte[] encoded = mapper.writeValueAsString(value).getBytes(StandardCharsets.UTF_8);
        FileTrees.writeAtomicSyncNewOrFail(file, encoded, ATOMIC_REPLACE_ERROR);
    }

    /** 回执安全状态持久化模型（对应 state.json 的 key 与 floor 字段） */
    @Getter
    @Setter
    static class State {

        private String key; // HMAC-SHA256 十六进制签名密钥
        private long floor; // 已持久化的单调时间戳下限（毫秒）

        State() {
        }

        State(String key, long floor) {
            this.key = key;
            this.floor = floor;
        }
    }
}
