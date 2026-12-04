package cn.foliagepeer.sharemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class ClientIpResolverTest {

    @Test
    void nonLoopbackRemoteIgnoresForwardedHeaders() {
        var exchange = exchange("10.1.2.3", "1.2.3.4, 203.0.113.9", "198.51.100.7");
        assertEquals("10.1.2.3", ClientIpResolver.resolve(exchange));
    }

    @Test
    void loopbackUsesLastForwardedEntryNotSpoofableFirst() {
        var exchange = exchange("127.0.0.1", "6.6.6.6, 203.0.113.9", null);
        assertEquals("203.0.113.9", ClientIpResolver.resolve(exchange));
    }

    @Test
    void loopbackWithoutForwardedFallsBackToRealIp() {
        var exchange = exchange("127.0.0.1", null, "198.51.100.7");
        assertEquals("198.51.100.7", ClientIpResolver.resolve(exchange));
    }

    @Test
    void loopbackWithoutHeadersReturnsLoopback() {
        var exchange = exchange("127.0.0.1", null, null);
        assertEquals("127.0.0.1", ClientIpResolver.resolve(exchange));
    }

    private static MockServerWebExchange exchange(String remoteIp, String forwardedFor,
                                                 String realIp) {
        var builder = MockServerHttpRequest.get("/share/demo")
            .remoteAddress(new InetSocketAddress(remoteIp, 45678));
        if (forwardedFor != null) {
            builder.header("X-Forwarded-For", forwardedFor);
        }
        if (realIp != null) {
            builder.header("X-Real-IP", realIp);
        }
        return MockServerWebExchange.from(builder.build());
    }
}
