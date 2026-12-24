package com.pilot.server.maintenance;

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
import com.pilot.server.store.PilotDataDir;

/**
 * 存储维护窗口请求拦截器，保护整个 API 请求及其附件与手机回执写入不与备份/清理并发冲突。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 15)
public class MaintenanceFilter extends OncePerRequestFilter {

    private final DataMaintenance maintenance; // 数据目录读写维护锁

    public MaintenanceFilter(PilotDataDir dataDir) {
        this.maintenance = Checks.isNotNull(dataDir, "dataDir 不能为空").maintenance();
    }

    /** 维护接口需要自己检查或申请独占访问，不能先把自己算成正在访问数据的普通请求。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return switch (path) {
            case "/api/maintenance/status", "/api/maintenance/backup", "/api/maintenance/backup/verify",
                "/api/maintenance/purge" -> true;
            default -> false;
        };
    }

    /** 拿不到访问许可时让客户端稍后重试，请求结束或抛错都要归还许可。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws IOException, ServletException {
        try (DataMaintenance.Scope scope = maintenance.tryActivity()) {
            if (scope == null) {
                response.setHeader("Retry-After", "2");
                response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "正在维护存储，请稍后重试");
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
