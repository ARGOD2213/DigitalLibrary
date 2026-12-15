package com.digitallibrary.web;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpResolverTest {

    private static MockHttpServletRequest request(String remote, String xff) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr(remote);
        if (xff != null) {
            r.addHeader("X-Forwarded-For", xff);
        }
        return r;
    }

    @Test
    void noHeader_usesSocketAddress() {
        assertThat(ClientIpResolver.resolve(request("203.0.113.9", null))).isEqualTo("203.0.113.9");
    }

    @Test
    void headerFromPublicPeer_isIgnored() {
        assertThat(ClientIpResolver.resolve(request("203.0.113.9", "1.1.1.1"))).isEqualTo("203.0.113.9");
    }

    @Test
    void headerFromPrivateProxy_usesRightMostHop_notClientForgedLeftMost() {
        // client forged "6.6.6.6"; nginx (172.18.0.5) appended the real peer 198.51.100.20
        assertThat(ClientIpResolver.resolve(request("172.18.0.5", "6.6.6.6, 198.51.100.20")))
                .isEqualTo("198.51.100.20");
        assertThat(ClientIpResolver.resolve(request("127.0.0.1", "198.51.100.21"))).isEqualTo("198.51.100.21");
    }

    @Test
    void hostnamesAreNeverResolved() {
        assertThat(ClientIpResolver.isTrustedProxy("localhost")).isFalse();
        assertThat(ClientIpResolver.isTrustedProxy("10.1.2.3")).isTrue();
        assertThat(ClientIpResolver.isTrustedProxy("8.8.8.8")).isFalse();
    }
}
