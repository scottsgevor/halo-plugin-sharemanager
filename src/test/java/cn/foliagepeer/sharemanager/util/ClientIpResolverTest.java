package cn.foliagepeer.sharemanager.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

class ClientIpResolverTest {

    @Test
    void nonLoopbackRemoteIgnoresForwardedHeadersWithoutTrustedProxies() {
        var exchange = exchange("10.1.2.3", "1.2.3.4, 203.0.113.9", "198.51.100.7");
        assertEquals("10.1.2.3", resolve(exchange));
    }

    @Test
    void loopbackUsesRightmostUntrustedEntry() {
        var exchange = exchange("127.0.0.1", "6.6.6.6, 203.0.113.9", null);
        assertEquals("203.0.113.9", resolve(exchange));
    }

    @Test
    void loopbackWithoutForwardedFallsBackToRealIp() {
        var exchange = exchange("127.0.0.1", null, "198.51.100.7");
        assertEquals("198.51.100.7", resolve(exchange));
    }

    @Test
    void loopbackWithoutHeadersReturnsLoopback() {
        var exchange = exchange("127.0.0.1", null, null);
        assertEquals("127.0.0.1", resolve(exchange));
    }

    @Test
    void trustedProxyWalksRightToLeftSkippingTrustedHops() {
        var trusted = List.of(ClientIpResolver.parseCidr("172.17.0.0/16").orElseThrow());
        var exchange = exchange("172.17.0.1",
            "6.6.6.6, 203.0.113.9, 172.17.0.2", null);

        assertEquals("203.0.113.9", ClientIpResolver.resolve(exchange, trusted));
    }

    @Test
    void trustedProxyIgnoresSpoofedLeftEntries() {
        var trusted = List.of(ClientIpResolver.parseCidr("172.17.0.0/16").orElseThrow());
        var exchange = exchange("172.17.0.1", "1.1.1.1, 203.0.113.9", null);

        assertEquals("203.0.113.9", ClientIpResolver.resolve(exchange, trusted));
    }

    @Test
    void invalidForwardedEntryStopsWalkAndFallsBackToPeer() {
        var trusted = List.of(ClientIpResolver.parseCidr("172.17.0.0/16").orElseThrow());
        var exchange = exchange("172.17.0.1", "203.0.113.9, not-an-ip", null);

        assertEquals("172.17.0.1", ClientIpResolver.resolve(exchange, trusted));
    }

    @Test
    void missingRemoteAddressIgnoresForwardedHeaders() {
        var builder = MockServerHttpRequest.get("/share/demo")
            .header("X-Forwarded-For", "203.0.113.9")
            .header("X-Real-IP", "198.51.100.7");
        var exchange = MockServerWebExchange.from(builder.build());

        assertEquals("unknown", ClientIpResolver.resolve(exchange, List.of()));
    }

    @Test
    void ipv6BucketsBy64Prefix() {
        var a = ClientIpResolver.bucket("2001:db8:1:2:aaaa::1");
        var b = ClientIpResolver.bucket("2001:db8:1:2:bbbb::99");

        assertEquals(a, b);
        assertNotEquals(a, ClientIpResolver.bucket("2001:db8:1:3::1"));
    }

    @Test
    void ipv4BucketUnchangedAndMappedV4TreatedAsIpv4() {
        assertEquals("203.0.113.9", ClientIpResolver.bucket("203.0.113.9"));
        assertEquals("203.0.113.9", ClientIpResolver.bucket("::ffff:203.0.113.9"));
        assertEquals("bogus", ClientIpResolver.bucket("bogus"));
    }

    @Test
    void parseCidrValidatesInput() {
        assertTrue(ClientIpResolver.parseCidr("10.0.0.0/8").isPresent());
        assertTrue(ClientIpResolver.parseCidr("2001:db8::/32").isPresent());
        assertTrue(ClientIpResolver.parseCidr("172.17.0.1").isPresent());
        assertTrue(ClientIpResolver.parseCidr("10.0.0.0/33").isEmpty());
        assertTrue(ClientIpResolver.parseCidr("2001:db8::/129").isEmpty());
        assertTrue(ClientIpResolver.parseCidr("example.com").isEmpty());
        assertTrue(ClientIpResolver.parseCidr("10.0.0.0/abc").isEmpty());
    }

    @Test
    void cidrMembershipRespectsPrefix() {
        var cidr = ClientIpResolver.parseCidr("172.17.0.0/16").orElseThrow();
        assertTrue(cidr.contains(address("172.17.0.1")));
        assertTrue(cidr.contains(address("172.17.255.254")));
        assertFalse(cidr.contains(address("172.18.0.1")));
        assertFalse(cidr.contains(address("2001:db8::1")));
    }

    private static java.net.InetAddress address(String ip) {
        return ClientIpResolver.parseLiteral(ip).orElseThrow();
    }

    private static String resolve(MockServerWebExchange exchange) {
        return ClientIpResolver.resolve(exchange, List.of());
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
