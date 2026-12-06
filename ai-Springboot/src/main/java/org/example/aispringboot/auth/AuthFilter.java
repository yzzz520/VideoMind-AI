/*
 * AuthFilter 解析 token。
 *
 * 只解析、不拦截：没带 token 或 token 过期都当匿名请求继续往下走，
 * 具体某个接口要不要求登录由 Controller 自己判断（目前是「有登录就按用户过滤，
 * 没有就只看匿名任务」）。这样前端还没接 token 的老客户端不会突然 401。
 *
 * token 有两个来源，按顺序取：
 *   1. Authorization: Bearer xxx —— 普通 XHR/fetch 走这个；
 *   2. ?token=xxx —— 给 <video src> 和 <a download> 用。
 *      这两类请求是浏览器自己发的，没法带自定义请求头，只能挂在查询串上。
 *
 * 解析结果放 ThreadLocal，请求结束时必须清掉，否则线程复用会串用户。
 */
package org.example.aispringboot.auth;

import java.io.IOException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;

    public AuthFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            String token = extractToken(request);
            if (token != null) {
                JwtService.JwtPayload payload = jwtService.parse(token);
                if (payload != null) {
                    AuthContext.set(payload.userId(), payload.role());
                }
            }
            chain.doFilter(request, response);
        } finally {
            AuthContext.clear();
        }
    }

    private String extractToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith(BEARER_PREFIX)) {
            String value = header.substring(BEARER_PREFIX.length()).trim();
            if (!value.isEmpty()) {
                return value;
            }
        }
        // 媒体流与下载链接只能把 token 放在查询串上
        String queryToken = request.getParameter("token");
        return queryToken != null && !queryToken.isBlank() ? queryToken.trim() : null;
    }

    /** 静态资源和视频流不值得过一遍解析，但本来开销就很小，这里只在预检请求上跳过 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod());
    }
}
