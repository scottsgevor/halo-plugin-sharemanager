package cn.foliagepeer.sharemanager.util;

import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;

/**
 * 解析客户端 IP：优先 remoteAddress，仅在回环地址时信任代理头。
 */
public final class ClientIpResolver {

    private ClientIpResolver() {
    }

    public static String resolve(ServerWebExchange exchange) {
        ServerHttpRequest request = exchange.getRequest();
        var remote = request.getRemoteAddress();
        var remoteIp = remote != null && remote.getAddress() != null
            ? remote.getAddress().getHostAddress()
            : "";
        if (!isLoopback(remoteIp)) {
            return remoteIp.isEmpty() ? "unknown" : remoteIp;
        }
        var forwarded = request.getHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            // 客户端可伪造首段；取可信代理追加的末段，单层代理假设见 README
            var parts = forwarded.split(",");
            var last = parts[parts.length - 1].trim();
            if (isIpLike(last)) {
                return last;
            }
        }
        var realIp = request.getHeaders().getFirst("X-Real-IP");
        if (realIp != null && isIpLike(realIp.trim())) {
            return realIp.trim();
        }
        return remoteIp.isEmpty() ? "unknown" : remoteIp;
    }

    private static boolean isLoopback(String ip) {
        return ip.isEmpty() || ip.startsWith("127.") || "0:0:0:0:0:0:0:1".equals(ip)
            || "::1".equals(ip);
    }

    private static boolean isIpLike(String value) {
        return !value.isEmpty() && value.length() <= 64
            && value.matches("[0-9a-fA-F:.]+");
    }
}
