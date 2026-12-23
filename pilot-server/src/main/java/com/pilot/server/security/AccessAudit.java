package com.pilot.server.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

import org.springframework.stereotype.Component;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 访问审计：仅记录拒绝、限流与令牌缺失事件，不逐条记录成功请求，且日志只记令牌是否存在而不落令牌明文。
 */
@Slf4j
@Component
public class AccessAudit {

    private static final ObjectMapper JSON = Jsons.mapper(); // 审计条目 JSON 编码器

    private final Path file; // 审计日志落盘路径（audit/access.jsonl）
    private final boolean enabled; // 是否开启访问审计落盘

    @Getter
    private static class Entry {
        private final String at; // 审计时间（ISO-8601）
        private final String remote; // 客户端来源地址
        private final String method; // HTTP 请求方法
        private final String path; // 请求路径
        private final int status; // 拒绝或限流状态码
        private final String reason; // 拒绝原因说明
        private final boolean token; // 请求是否携带了访问令牌

        Entry(String at, String remote, String method, String path, int status, String reason, boolean token) {
            this.at = at;
            this.remote = remote;
            this.method = method;
            this.path = path;
            this.status = status;
            this.reason = reason;
            this.token = token;
        }
    }

    public AccessAudit(PilotDataDir dataDir, SecurityProperties properties) {
        this.file = Checks.isNotNull(dataDir, "dataDir 不能为空").file("audit", "access.jsonl");
        this.enabled = Checks.isNotNull(properties, "properties 不能为空").audit();
    }

    /** 追加写入一条拒绝或限流审计记录；落盘失败不影响正常请求处理 */
    public void record(String remote, String method, String path, int status, String reason, boolean tokenPresent) {
        if (!enabled) {
            return;
        }
        String line = JSON.writeValueAsString(new Entry(Instant.now().toString(), nonNull(remote), nonNull(method),
            nonNull(path), status, nonNull(reason), tokenPresent)) + System.lineSeparator();
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, line, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.debug("写入访问审计失败（不影响请求处理）", e);
        }
    }

    /** 返回审计日志文件路径 */
    public Path file() {
        return file;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
