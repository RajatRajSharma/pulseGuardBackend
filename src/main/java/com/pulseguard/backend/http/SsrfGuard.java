package com.pulseguard.backend.http;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.function.Function;

/**
 * Stops a webhook URL from being used to reach our own network (SSRF: server-side request forgery).
 * A customer chooses the URL, so without this check they could make our server call
 * {@code http://169.254.169.254/} (cloud credentials), {@code http://localhost:6379/} (our Redis) and so on.
 *
 * The guard resolves the host name itself and blocks the call if ANY address it resolves to is internal.
 * Checking the name is not enough: any name can point at an internal address ({@code 127.0.0.1.nip.io}), and
 * numbers can be written in many ways ({@code 127.1}, {@code 2130706433}, {@code ::ffff:127.0.0.1}).
 * Looking at the resolved address, after the system has parsed the name, covers all of these.
 * If the name cannot be resolved the call is blocked too: when in doubt, refuse.
 */
public class SsrfGuard {

    /** The URL points somewhere we do not call. The message says why and is safe to show to the tenant. */
    public static class BlockedTargetException extends RuntimeException {
        public BlockedTargetException(String message) {
            super(message);
        }
    }

    private final Function<String, InetAddress[]> resolver;
    private final boolean allowPrivateNetworks;

    /**
     * @param allowPrivateNetworks development only: also allow loopback and private ranges (10.x, 192.168.x, localhost),
     *                             so a receiver on the developer's machine can be used. Link-local addresses, which
     *                             include the cloud metadata address 169.254.169.254, stay blocked in every mode.
     */
    public SsrfGuard(boolean allowPrivateNetworks) {
        this(allowPrivateNetworks, SsrfGuard::resolveWithTheSystem);
    }

    /** The resolver can be replaced so tests need no DNS. */
    public SsrfGuard(boolean allowPrivateNetworks, Function<String, InetAddress[]> resolver) {
        this.allowPrivateNetworks = allowPrivateNetworks;
        this.resolver = resolver;
    }

    private static InetAddress[] resolveWithTheSystem(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new BlockedTargetException("host cannot be resolved");
        }
    }

    /**
     * Checks the URL and returns the address that was checked.
     *
     * @throws BlockedTargetException if the URL must not be called
     */
    public InetAddress assertSafe(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new BlockedTargetException("only http and https URLs are allowed");
        }
        if (uri.getRawUserInfo() != null) {
            // "http://good.example@evil.example/" shows one host to a reader and goes to another.
            throw new BlockedTargetException("credentials in the URL are not allowed");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BlockedTargetException("URL has no valid host");
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);   // IPv6 literal
        }
        if (host.indexOf('%') >= 0) {
            throw new BlockedTargetException("IPv6 zone identifiers are not allowed");
        }

        InetAddress[] addresses = resolver.apply(host);
        if (addresses == null || addresses.length == 0) {
            throw new BlockedTargetException("host cannot be resolved");
        }
        // A name can have several addresses and the client may pick any of them, so every one must be safe.
        for (InetAddress address : addresses) {
            String reason = blockedReason(address);
            if (reason != null) {
                throw new BlockedTargetException("target address is not allowed (" + reason + ")");
            }
        }
        return addresses[0];
    }

    /** Returns why the address is blocked, or null if it may be called. */
    String blockedReason(InetAddress address) {
        byte[] b = address.getAddress();
        if (b.length == 4) {
            return blockedIpv4(b[0] & 0xff, b[1] & 0xff, b[2] & 0xff, b[3] & 0xff);
        }
        return blockedIpv6(b);
    }

    private String blockedIpv4(int a, int b, int c, int d) {
        if (a == 169 && b == 254) {
            return "link-local / cloud metadata";            // never allowed, not even in development
        }
        if (a == 224 || a == 225 || a == 226 || a == 227 || a == 228 || a == 229 || a == 230 || a == 231
                || (a >= 232 && a <= 239)) {
            return "multicast";
        }
        if (a >= 240) {
            return "reserved or broadcast";
        }
        if (a == 0) {
            return "this-network (0.0.0.0/8)";
        }
        if (a == 127) {
            return allowPrivateNetworks ? null : "loopback";
        }
        if (a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)) {
            return allowPrivateNetworks ? null : "private network";
        }
        if (a == 100 && b >= 64 && b <= 127) {
            return "carrier-grade NAT (100.64.0.0/10)";       // includes Alibaba Cloud metadata, 100.100.100.200
        }
        if (a == 192 && b == 0 && c == 0) {
            return "IETF protocol assignments (192.0.0.0/24)";
        }
        if (a == 192 && b == 0 && c == 2 || a == 198 && b == 51 && c == 100 || a == 203 && b == 0 && c == 113) {
            return "documentation range";
        }
        if (a == 192 && b == 88 && c == 99) {
            return "6to4 relay (192.88.99.0/24)";
        }
        if (a == 198 && (b == 18 || b == 19)) {
            return "benchmarking range (198.18.0.0/15)";
        }
        return null;
    }

    private String blockedIpv6(byte[] b) {
        // IPv6 forms that carry an IPv4 address inside: check the IPv4 address that is really meant.
        if (allZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
            return blockedIpv4(b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff);        // ::ffff:a.b.c.d
        }
        if (allZero(b, 0, 15)) {
            if (b[15] == 1) {
                return allowPrivateNetworks ? null : "loopback";                                // ::1
            }
            if (b[15] == 0) {
                return "unspecified address (::)";
            }
        }
        if (allZero(b, 0, 12)) {
            return blockedIpv4(b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff);        // ::a.b.c.d (old IPv4-compatible form)
        }
        if (b[0] == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b && allZero(b, 4, 12)) {
            return blockedIpv4(b[12] & 0xff, b[13] & 0xff, b[14] & 0xff, b[15] & 0xff);        // 64:ff9b::/96 (NAT64)
        }
        if ((b[0] & 0xff) == 0x20 && (b[1] & 0xff) == 0x02) {
            return blockedIpv4(b[2] & 0xff, b[3] & 0xff, b[4] & 0xff, b[5] & 0xff);            // 2002::/16 (6to4)
        }
        if ((b[0] & 0xff) == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00) {
            return "Teredo tunnel (2001::/32)";
        }

        if ((b[0] & 0xff) == 0xfe && (b[1] & 0xc0) == 0x80) {
            return "link-local";                                  // fe80::/10, never allowed
        }
        if ((b[0] & 0xff) == 0xff) {
            return "multicast";
        }
        if ((b[0] & 0xff) == 0x20 && b[1] == 0x01 && (b[2] & 0xff) == 0x0d && (b[3] & 0xff) == 0xb8) {
            return "documentation range";
        }
        if (b[0] == 0x01 && b[1] == 0x00 && allZero(b, 2, 8)) {
            return "discard-only range (100::/64)";
        }
        if ((b[0] & 0xfe) == 0xfc) {
            return allowPrivateNetworks ? null : "unique local address (fc00::/7)";   // includes AWS fd00:ec2::254
        }
        if ((b[0] & 0xff) == 0xfe && (b[1] & 0xc0) == 0xc0) {
            return allowPrivateNetworks ? null : "site-local (fec0::/10)";
        }
        return null;
    }

    private static boolean allZero(byte[] bytes, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
