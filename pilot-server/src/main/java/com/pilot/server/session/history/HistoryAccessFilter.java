package com.pilot.server.session.history;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.pilot.kit.util.Checks;
import com.pilot.server.store.DataMaintenance;

/**
 * 会话历史访问排空过滤器：回退期间拒绝同会话 API 读取，防止任务文件与数据库之间的中间状态对外暴露。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 16)
public class HistoryAccessFilter extends OncePerRequestFilter {

    private static final String SESSIONS_PREFIX = "/api/sessions/"; // 会话 API 路径前缀
    private static final String RESTORE_SUFFIX = "/checkpoints/restore"; // 检查点回退端点后缀
    private static final String UNDO_RESTORE_SUFFIX = "/checkpoints/undo-restore"; // 撤销回退端点后缀

    private final HistoryEditCoordinator history; // 历史编辑读写锁协调器

    public HistoryAccessFilter(HistoryEditCoordinator history) {
        this.history = Checks.isNotNull(history, "history 不能为空");
    }

    /** 恢复期间让客户端稍后再试，避免页面读到一半新一半旧的历史。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws IOException, ServletException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (shouldBypass(request.getMethod(), path)) {
            chain.doFilter(request, response);
            return;
        }
        String sessionId = extractSessionId(path);
        // 读许可要覆盖后面整个请求，不能检查完就立刻还回去。
        try (DataMaintenance.Scope scope = history.tryRead(sessionId)) {
            if (scope == null) {
                response.setHeader("Retry-After", "2");
                response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "正在恢复会话历史，请稍后重试");
            } else {
                chain.doFilter(request, response);
            }
        }
    }

    // 非会话路径或检查点回退/撤销自身的写请求直接放行，避免自我阻塞
    private static boolean shouldBypass(String method, String path) {
        if (!path.startsWith(SESSIONS_PREFIX)) {
            return true;
        }
        return "POST".equals(method) && (path.endsWith(RESTORE_SUFFIX) || path.endsWith(UNDO_RESTORE_SUFFIX));
    }

    private static String extractSessionId(String path) {
        String tail = path.substring(SESSIONS_PREFIX.length());
        int slash = tail.indexOf('/');
        return slash < 0 ? tail : tail.substring(0, slash);
    }
}
