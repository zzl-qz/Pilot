package com.pilot.server.mobile.receipt;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import com.pilot.kit.util.Checks;
import com.pilot.server.attachment.AttachmentBodyLimitFilter;
import com.pilot.server.attachment.AttachmentLimits;

/**
 * 手机与 Web 写操作持久回执过滤器：先落盘占位再执行，断电时宁可返回待核实也不自动重做命令；
 * 相同标识必须对应相同方法、路径与请求体，回执不保存附件或指令正文。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class MobileRequestFilter extends OncePerRequestFilter {

    private static final int MAX_RESPONSE = 16 * 1024 * 1024; // 单条回执允许缓存的最大响应体字节数
    private static final int MAX_BODY = 12 * 1024 * 1024; // 移动端写请求体默认字节上限
    private static final Pattern REQUEST_ID_PATTERN =
        Pattern.compile("[a-f0-9]{64}:" + MobileReceiptStore.TOKEN_PATTERN); // 持久请求标识格式

    private final MobileReceiptStore receipts; // 持久回执存储服务
    private final AttachmentLimits limits; // 附件与消息请求体大小上限配置

    public MobileRequestFilter(MobileReceiptStore receipts) {
        this(receipts, AttachmentLimits.defaults());
    }

    @Autowired
    public MobileRequestFilter(MobileReceiptStore receipts, AttachmentLimits limits) {
        this.receipts = Checks.isNotNull(receipts, "receipts 不能为空");
        this.limits = Checks.isNotNull(limits, "limits 不能为空");
    }

    /** 手机写请求可能在断线后重发，用持久编号找回之前的结果。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String id = request.getHeader("X-Pilot-Request-Id");
        if (id == null || "GET".equals(request.getMethod())) {
            // 普通请求还能照常走，手机写操作缺少编号时不能放行。
            if (isMissingMobileWriteId(request, id)) {
                failure(response, 400, "写操作必须提供持久请求标识", true);
                return;
            }
            chain.doFilter(request, response);
            return;
        }
        if (!REQUEST_ID_PATTERN.matcher(id).matches()) {
            failure(response, 400, "无效的请求标识", true);
            return;
        }

        // 比上限多读一个字节，刚好到上限和超限就能区分开。
        long budget = resolveBodyBudget(request);
        byte[] body = request.getInputStream().readNBytes((int)Math.min(budget + 1, Integer.MAX_VALUE));
        if (body.length > budget) {
            failure(response, 413, "附件或消息过大", false);
            return;
        }

        // 先对本次内容做标记，再把查旧回执和执行新操作放进同一把锁。
        String fingerprint = buildFingerprint(request, body);
        receipts.withRequestLock(id, () -> handleWithReceipt(request, response, chain, id, body, fingerprint));
    }

    /** 有回执先看能不能重放，确实没执行过才把请求交给业务处理。 */
    private void handleWithReceipt(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
        String id, byte[] body, String fingerprint) throws IOException, ServletException {
        try {
            MobileReceiptStore.Receipt saved = receipts.get(id);
            if (saved != null) {
                replaySaved(response, saved, fingerprint);
                return;
            }
            executeAndRecord(request, response, chain, id, body, fingerprint);
        } catch (MobileReceiptStore.Rejected e) {
            response.setHeader("X-Pilot-Receipt-Error", e.code());
            failure(response, e.status(), e.getMessage(), e.uncertain());
        }
    }

    /** 编号一样还要核对内容，上次执行结果不明时让用户先查记录。 */
    private void replaySaved(HttpServletResponse response, MobileReceiptStore.Receipt saved, String fingerprint)
        throws IOException {
        if (!saved.fingerprint().equals(fingerprint)) {
            failure(response, 409, "同一请求标识不能用于不同操作", true);
            return;
        }
        if (saved.status() == 0) {
            failure(response, 409, "上次操作的结果待核实，请查看任务记录；不会自动重复执行", true);
            return;
        }
        response.setStatus(saved.status());
        response.setContentType(saved.contentType());
        response.setHeader("X-Pilot-Replayed", "true");
        response.getOutputStream().write(Base64.getDecoder().decode(saved.body()));
    }

    /** 先留执行中的记录，再写实际结果，最后才把响应发给手机。 */
    private void executeAndRecord(HttpServletRequest request, HttpServletResponse response, FilterChain chain,
        String id, byte[] body, String fingerprint) throws IOException, ServletException {
        long expires = receipts.validateNew(id);
        long created = receipts.now();
        // 先落盘状态为 0 的占位回执，确保执行中途异常中断后不会静默重做
        receipts.save(id,
            new MobileReceiptStore.Receipt(fingerprint, 0, "application/json", "", created, expires, 0));

        ContentCachingResponseWrapper cached = new ContentCachingResponseWrapper(response);
        chain.doFilter(new RepeatableBodyRequest(request, body), cached);
        if (cached.getContentSize() > MAX_RESPONSE) {
            failure(response, 507, "响应超过回执上限，结果待核实，请查看任务记录", true);
            return;
        }
        String contentType = cached.getContentType() == null ? "application/json" : cached.getContentType();
        String encodedBody = Base64.getEncoder().encodeToString(cached.getContentAsByteArray());
        receipts.save(id, new MobileReceiptStore.Receipt(fingerprint, cached.getStatus(), contentType, encodedBody,
            created, expires, 0));
        cached.copyBodyToResponse();
    }

    /** 普通消息请求按附件上传限额读取，带设备编号的手机请求另有限制。 */
    private long resolveBodyBudget(HttpServletRequest request) {
        if (AttachmentBodyLimitFilter.isMessageRequest(request) && request.getHeader("X-Pilot-Device-Id") == null) {
            return limits.maxRequestBytes();
        }
        return MAX_BODY;
    }

    private static boolean isMissingMobileWriteId(HttpServletRequest request, String id) {
        return id == null && request.getHeader("X-Pilot-Device-Id") != null && !"GET".equals(request.getMethod())
            && !"/api/mobile/receipts/ack".equals(request.getRequestURI());
    }

    private static String buildFingerprint(HttpServletRequest request, byte[] body) {
        String raw = request.getMethod() + " " + request.getRequestURI() + "?" + request.getQueryString() + "\n"
            + MobileReceiptStore.digest(body);
        return MobileReceiptStore.digest(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static void failure(HttpServletResponse response, int status, String message, boolean uncertain)
        throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"message\":\"" + message + "\",\"uncertain\":" + uncertain + "}");
    }

    /** 可重复读取已缓存请求体的包装器，供下游控制器正常反序列化 */
    private static class RepeatableBodyRequest extends HttpServletRequestWrapper {

        private final byte[] bytes; // 已读取的原始请求体字节

        RepeatableBodyRequest(HttpServletRequest request, byte[] bytes) {
            super(request);
            this.bytes = bytes;
        }

        /** 过滤器已经读过原始请求，把缓存的字节交给后面的接口再读一次。 */
        @Override
        public ServletInputStream getInputStream() {
            // 每次都从头读，不能把上个读取者停下的位置传给下一个。
            ByteArrayInputStream input = new ByteArrayInputStream(bytes);
            return new ServletInputStream() {
                @Override
                public int read() {
                    return input.read();
                }

                @Override
                public int read(byte[] buffer, int offset, int length) {
                    return input.read(buffer, offset, length);
                }

                // 数据全在内存里，读完最后一个字节就算结束。
                @Override
                public boolean isFinished() {
                    return input.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("同步写请求");
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
