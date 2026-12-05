package com.notelab.web;

import com.notelab.common.CPermGuard;
import com.notelab.common.JsonUtil;
import com.notelab.common.PermGuard;
import com.notelab.controller.AuthUtil;
import com.notelab.controller.CAuthUtil;
import com.notelab.dao.PermDao;
import com.notelab.service.PermService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.UrlPathHelper;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 接口级权限拦截器（默认拒绝），由 {@link WebConfig} 注册到 {@code /api/**}。
 *
 * <p>位于 {@code com.notelab.web} 顶层装配包（2026-12-05 从 {@code common} 迁出），
 * 切断 {@code common -> controller/service/dao} 的反向依赖环。
 */
public final class ApiPermInterceptor implements HandlerInterceptor {

    private final UrlPathHelper pathHelper = new UrlPathHelper();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) return true;

        String path = pathHelper.getPathWithinApplication(request);

        if (PermGuard.isPublic(path)) return true;

        Map<String, Object> user = AuthUtil.user(request);
        if (user == null) {
            Map<String, Object> cUser = CAuthUtil.user(request);
            if (cUser == null) return true;
            Object group = cUser.get("group_code");
            Set<String> cCodes = group == null
                    ? Set.of()
                    : new HashSet<>(PermService.cGroupRouteCodes(group.toString()));
            if (cCodes.isEmpty()) return true;
            String cReason = CPermGuard.denyReason(path, request.getMethod(), cCodes);
            if (cReason == null) return true;
            writeDenied(response, cReason);
            return false;
        }

        if (PermService.isSuperAdmin(user)) return true;

        Object role = user.get("role");
        Set<String> codes = role == null
                ? Set.of()
                : new HashSet<>(PermDao.roleRouteCodes(role.toString()));

        String reason = PermGuard.denyReason(path, request.getMethod(), codes);
        if (reason == null) return true;
        writeDenied(response, reason);
        return false;
    }

    private static void writeDenied(HttpServletResponse response, String reason) throws java.io.IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(JsonUtil.write(Map.of("error", reason)));
    }
}
