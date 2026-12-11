package com.zeqi.application.security;

import com.zeqi.application.controller.SystemLifecycleController;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 敏感本地管理接口访问守卫。
 * <p>
 * 当前阶段强制要求请求来自本机回环地址且 Host 为本机回环名，防止局域网/公网无鉴权修改浏览器执行路径或导出诊断日志。
 * 后续若在 NAS / Docker ({@code SERVER}) 模式落地远端访问密码锁（T-14），只需在本类单点扩展已鉴权会话放行逻辑。
 */
@Slf4j
public final class LocalAccessGuard {

    private LocalAccessGuard() {
    }

    public static boolean isLoopbackRequest(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String host = request.getServerName();
        boolean localHost = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "[::1]".equals(host);
        return localHost && SystemLifecycleController.isLoopbackAddress(request.getRemoteAddr());
    }

    public static void requireLocalAccess(HttpServletRequest request, String forbiddenMessage) {
        if (!isLoopbackRequest(request)) {
            String remote = request != null ? request.getRemoteAddr() : "null";
            String host = request != null ? request.getServerName() : "null";
            log.warn("拒绝非本机回环请求访问敏感本地接口: host={}, remoteAddr={}", host, remote);
            String msg = (forbiddenMessage != null && !forbiddenMessage.isBlank())
                    ? forbiddenMessage
                    : "出于安全考虑，该功能仅允许本机访问";
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, msg);
        }
    }
}
