package cn.foliagepeer.sharemanager.util;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.server.ServerWebExchange;

/**
 * 解析客户端 IP：仅在直连对端可信（回环或配置的代理网段）时信任转发头。
 */
public final class ClientIpResolver {

    private static final int MAX_FORWARDED_ENTRIES = 16;

    private ClientIpResolver() {
    }

    /** 可信代理网段。 */
    public record Cidr(byte[] network, int prefixBits) {

        public boolean contains(InetAddress address) {
            var bytes = address.getAddress();
            if (bytes.length != network.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (bytes[i] != network[i]) {
                    return false;
                }
            }
            int remainder = prefixBits % 8;
            if (remainder == 0) {
                return true;
            }
            int mask = 0xFF << (8 - remainder);
            return (bytes[fullBytes] & mask) == (network[fullBytes] & mask);
        }
    }

    public static String resolve(ServerWebExchange exchange, List<Cidr> trustedProxies) {
        ServerHttpRequest request = exchange.getRequest();
        var remote = request.getRemoteAddress();
        var remoteIp = remote != null && remote.getAddress() != null
            ? remote.getAddress().getHostAddress()
            : "";
        if (!isTrusted(remoteIp, trustedProxies)) {
            return remoteIp.isEmpty() ? "unknown" : remoteIp;
        }
        var forwarded = request.getHeaders().getFirst("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            // 从右向左跳过可信代理，取得第一个客户端无法伪造的地址
            var parts = forwarded.split(",");
            int from = Math.max(0, parts.length - MAX_FORWARDED_ENTRIES);
            for (int i = parts.length - 1; i >= from; i--) {
                var parsed = parseLiteral(parts[i]);
                if (parsed.isEmpty()) {
                    break;
                }
                if (!isTrusted(parsed.get(), trustedProxies)) {
                    return parsed.get().getHostAddress();
                }
            }
        }
        var realIp = request.getHeaders().getFirst("X-Real-IP");
        if (realIp != null) {
            var parsed = parseLiteral(realIp);
            if (parsed.isPresent()) {
                return parsed.get().getHostAddress();
            }
        }
        return remoteIp.isEmpty() ? "unknown" : remoteIp;
    }

    /** 限速桶：IPv6 按 /64 归并，IPv4 原样；解析失败回退原串。 */
    public static String bucket(String ip) {
        var parsed = parseLiteral(ip);
        if (parsed.isEmpty()) {
            return ip;
        }
        var address = parsed.get();
        if (address instanceof Inet6Address) {
            var bytes = address.getAddress();
            for (int i = 8; i < bytes.length; i++) {
                bytes[i] = 0;
            }
            try {
                return InetAddress.getByAddress(bytes).getHostAddress();
            } catch (UnknownHostException e) {
                return ip;
            }
        }
        return address.getHostAddress();
    }

    public static Optional<Cidr> parseCidr(String value) {
        if (value == null) {
            return Optional.empty();
        }
        var text = value.trim();
        if (text.isEmpty()) {
            return Optional.empty();
        }
        var slash = text.indexOf('/');
        var parsed = parseLiteral(slash < 0 ? text : text.substring(0, slash));
        if (parsed.isEmpty()) {
            return Optional.empty();
        }
        var address = parsed.get();
        var bytes = address.getAddress();
        int maxBits = bytes.length * 8;
        int prefixBits = maxBits;
        if (slash >= 0) {
            var prefix = text.substring(slash + 1);
            if (!prefix.matches("\\d{1,3}")) {
                return Optional.empty();
            }
            prefixBits = Integer.parseInt(prefix);
            if (prefixBits > maxBits) {
                return Optional.empty();
            }
        }
        var network = new byte[bytes.length];
        int fullBytes = prefixBits / 8;
        System.arraycopy(bytes, 0, network, 0, fullBytes);
        int remainder = prefixBits % 8;
        if (remainder != 0) {
            network[fullBytes] = (byte) (bytes[fullBytes] & (0xFF << (8 - remainder)));
        }
        return Optional.of(new Cidr(network, prefixBits));
    }

    private static boolean isTrusted(String ip, List<Cidr> trustedProxies) {
        if (isLoopback(ip)) {
            return true;
        }
        return parseLiteral(ip)
            .map(address -> isTrusted(address, trustedProxies))
            .orElse(false);
    }

    private static boolean isTrusted(InetAddress address, List<Cidr> trustedProxies) {
        if (address.isLoopbackAddress()) {
            return true;
        }
        for (var cidr : trustedProxies) {
            if (cidr.contains(address)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLoopback(String ip) {
        if (ip == null || ip.isEmpty()) {
            return false;
        }
        return ip.startsWith("127.")
            || "0:0:0:0:0:0:0:1".equals(ip) || "::1".equals(ip);
    }

    /**
     * 严格解析 IP 字面量：IPv4 自解析；含 {@code :} 且字符集受限的串不可能是主机名，
     * 才交给 JDK 解析，确保不可信输入不会触发 DNS。
     */
    static Optional<InetAddress> parseLiteral(String value) {
        if (value == null) {
            return Optional.empty();
        }
        var text = value.trim();
        if (text.isEmpty() || text.length() > 64) {
            return Optional.empty();
        }
        if (text.matches("\\d{1,3}(\\.\\d{1,3}){3}")) {
            return parseIpv4(text);
        }
        if (text.indexOf(':') >= 0 && text.matches("[0-9a-fA-F:.]+")) {
            try {
                var address = InetAddress.getByName(text);
                if (address instanceof Inet6Address || address instanceof Inet4Address) {
                    return Optional.of(address);
                }
            } catch (UnknownHostException e) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static Optional<InetAddress> parseIpv4(String text) {
        var parts = text.split("\\.");
        var bytes = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            var part = parts[i];
            if (part.length() > 1 && part.startsWith("0")) {
                return Optional.empty();
            }
            int value = Integer.parseInt(part);
            if (value > 255) {
                return Optional.empty();
            }
            bytes[i] = (byte) value;
        }
        try {
            return Optional.of(InetAddress.getByAddress(bytes));
        } catch (UnknownHostException e) {
            return Optional.empty();
        }
    }
}
