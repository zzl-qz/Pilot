package com.pilot.server.attachment;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

import com.pilot.kit.util.Checks;

/**
 * 消息入口请求体总量预检过滤器：仅作用于 POST /api/sessions/{id}/messages（含分块传输），
 * 在 Jackson 解析正文前按 Content-Length 早拒并对实际读取字节计数，先于移动端请求回执读取正文。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 19)
public class AttachmentBodyLimitFilter extends OncePerRequestFilter {

    private static final Pattern MESSAGE_PATH = Pattern.compile("^/api/sessions/[^/]+/messages(?:;[^/]*)?/?$"); // 消息发送端点路径
    private static final String EXCEEDED_MESSAGE = "附件或消息数据超过总量预算"; // 超限错误提示

    private final AttachmentLimits limits; // 附件与请求体总量预算源

    public AttachmentBodyLimitFilter(AttachmentLimits limits) {
        this.limits = Checks.isNotNull(limits, "limits 不能为空");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isMessageRequest(request);
    }

    public static boolean isMessageRequest(HttpServletRequest request) {
        // 容器映射后的 servletPath 已解码，防止 %6dessages 等等价 URL 绕过入口限流
        String path = request.getServletPath();
        if (path == null || path.isEmpty()) {
            path = request.getRequestURI().substring(request.getContextPath().length());
        }
        return "POST".equalsIgnoreCase(request.getMethod()) && MESSAGE_PATH.matcher(path).matches();
    }

    /** 先看报上来的长度，再按实际读到的字节数把关。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        long budget = (request.getHeader("X-Pilot-Device-Id") == null ? limits : limits.mobile()).maxRequestBytes();
        if (request.getContentLengthLong() > budget) {
            reject(response);
            return;
        }
        // 分块上传时可能没有 Content-Length，读字符和读字节都得走同一个计数器。
        LimitedInput input = new LimitedInput(request.getInputStream(), budget);
        HttpServletRequest bounded = new HttpServletRequestWrapper(request) {
            @Override
            public ServletInputStream getInputStream() {
                return input;
            }

            @Override
            public BufferedReader getReader() {
                String encoding = getCharacterEncoding();
                Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
                return new BufferedReader(new InputStreamReader(input, charset));
            }
        };
        try {
            chain.doFilter(bounded, response);
        } catch (IOException | ServletException | RuntimeException e) {
            // 只接手超限引起的异常，别把业务报错也回成附件过大。
            if (!input.exceeded) {
                throw e;
            }
        }
        // 下游可能已经写了半截响应，没发出去才来得及换成 413。
        if (input.exceeded && !response.isCommitted()) {
            response.resetBuffer();
            reject(response);
        }
    }

    private void reject(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"message\":\"" + EXCEEDED_MESSAGE + "\"}");
    }

    private static class LimitedInput extends ServletInputStream {

        private final ServletInputStream input; // 底层请求输入流
        private long remaining; // 剩余可读取字节预算
        private boolean exceeded; // 是否已越界触发熔断

        private LimitedInput(ServletInputStream input, long budget) {
            this.input = input;
            this.remaining = budget;
        }

        // 读到流末尾不扣额度，刚好用完额度也允许读到末尾。
        private int count(int bytes) {
            if (bytes > 0) {
                remaining -= bytes;
            }
            if (remaining < 0) {
                exceeded = true;
                throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, EXCEEDED_MESSAGE);
            }
            return bytes;
        }

        @Override
        public int read() throws IOException {
            int value = input.read();
            count(value < 0 ? 0 : 1);
            return value;
        }

        /** 多读一个字节，才能区分刚好读完和后面还有数据。 */
        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, buffer.length);
            return count(input.read(buffer, offset, (int)Math.min(length, Math.max(1, remaining + 1))));
        }

        @Override
        public boolean isFinished() {
            return exceeded || input.isFinished();
        }

        @Override
        public boolean isReady() {
            return input.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            input.setReadListener(listener);
        }
    }
}
