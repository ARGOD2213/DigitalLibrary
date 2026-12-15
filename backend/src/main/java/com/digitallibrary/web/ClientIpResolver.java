package com.digitallibrary.web;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Resolves the client IP used for rate limiting and audit logs.
 *
 * <p>X-Forwarded-For is client-controlled, so it is only trusted when the direct peer
 * is a private/loopback address (our own nginx / load balancer). In that case the
 * right-most entry is used: it is the address our proxy itself saw and appended,
 * whereas left-most entries can be forged by the caller. A request that reaches the
 * backend directly from a public address is keyed by its socket address.
 */
public final class ClientIpResolver {

    private ClientIpResolver() {
    }

    public static String resolve(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        String xff = request.getHeader("X-Forwarded-For");
        if (xff == null || xff.isBlank() || !isTrustedProxy(remote)) {
            return remote;
        }
        String[] hops = xff.split(",");
        String last = hops[hops.length - 1].trim();
        return last.isEmpty() ? remote : last;
    }

    static boolean isTrustedProxy(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        // Only parse literal IPs; never trigger a DNS lookup here.
        if (!address.matches("[0-9a-fA-F:.]+")) {
            return false;
        }
        try {
            InetAddress inet = InetAddress.getByName(address);
            return inet.isLoopbackAddress() || inet.isSiteLocalAddress() || inet.isLinkLocalAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
