package com.zipe.aiteam.monitor;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;

/**
 * server.address 已固定 127.0.0.1；這是第二道防線：即使綁定被意外改動，非本機來源一律 403。
 * 監控頁沒有登入，遠端存取請用 SSH tunnel。
 */
@Component
@ConditionalOnWebApplication
public class LoopbackOnlyFilter extends OncePerRequestFilter {
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (Boolean.parseBoolean(System.getenv("AI_TEAM_METRICS_SUMMARY_ONLY"))
                && !("GET".equals(request.getMethod()) && "/monitor/api/metrics/summary".equals(request.getRequestURI()))) {
            response.setStatus(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        if (!loopback(request.getRemoteAddr())) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "監控頁只接受本機連線，請使用 SSH tunnel");
            return;
        }
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        chain.doFilter(request, response);
    }

    static boolean loopback(String address) {
        if (address == null || address.isBlank()) return false;
        // 只接受字面 IP，避免以主機名觸發 DNS 查詢。
        if (!address.matches("[0-9.]+|[0-9a-fA-F:]+")) return false;
        try { return InetAddress.getByName(address).isLoopbackAddress(); }
        catch (Exception e) { return false; }
    }
}
