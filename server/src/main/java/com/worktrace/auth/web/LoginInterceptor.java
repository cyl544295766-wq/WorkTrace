package com.worktrace.auth.web;

import com.worktrace.auth.dto.LoginUser;
import com.worktrace.auth.mapper.SysUserMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;

/**
 * 登录态拦截器：拦截 /api/**（登录接口除外）。
 * HttpSession 中没有 LOGIN_USER 时返回 401 + 统一响应体（code=401，未登录）。
 */
@Component
public class LoginInterceptor implements HandlerInterceptor {

    private final SysUserMapper users;

    public LoginInterceptor(SysUserMapper users) {
        this.users = users;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        HttpSession session = request.getSession(false);
        if (session != null && session.getAttribute(LoginUser.SESSION_KEY) instanceof LoginUser login) {
            // 管理端禁用与清理会话可能分步完成，旧 Cookie 不能越过账号状态检查。
            var user = users.selectById(login.getId());
            if (user != null && Integer.valueOf(1).equals(user.getStatus())
                    && user.getUsername().equals(login.getUsername())) {
                return true;
            }
            session.invalidate();
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":401,\"message\":\"未登录或会话已过期\",\"data\":null}");
        return false;
    }
}
