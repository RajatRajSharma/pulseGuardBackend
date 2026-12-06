package com.pulseguard.backend.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tricky inputs. Most use the real system resolver: the addresses are literals or "localhost", so no DNS server is asked.
 * Whatever the system makes of a strange spelling (for example "127.1"), the result must be blocked: either it resolves
 * to a blocked address, or it does not resolve at all, and unresolvable is blocked too.
 */
class SsrfGuardTest {

    private final SsrfGuard strict = new SsrfGuard(false);
    private final SsrfGuard dev = new SsrfGuard(true);

    private void assertBlocked(SsrfGuard guard, String url) {
        assertThatThrownBy(() -> guard.assertSafe(URI.create(url)))
                .as(url)
                .isInstanceOf(SsrfGuard.BlockedTargetException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://localhost/hook",
            "http://localhost./hook",                      // trailing dot
            "http://LOCALHOST/hook",
            "http://127.0.0.1/hook",
            "http://127.1/hook",                           // short form of 127.0.0.1
            "http://127.255.255.254/hook",                 // all of 127.0.0.0/8
            "http://2130706433/hook",                      // 127.0.0.1 as one decimal number
            "http://0x7f000001/hook",                      // hexadecimal
            "http://0/hook",                               // 0.0.0.0
            "http://0.0.0.0/hook",
            "http://[::1]/hook",                           // IPv6 loopback
            "http://[::]/hook",
            "http://[0:0:0:0:0:0:0:1]/hook",
            "http://[::ffff:127.0.0.1]/hook",              // IPv4 inside IPv6
            "http://[::ffff:7f00:1]/hook",                 // the same, written in hex
            "http://[::127.0.0.1]/hook",                   // old IPv4-compatible form
            "http://[64:ff9b::7f00:1]/hook",               // NAT64 around 127.0.0.1
            "http://[2002:7f00:1::]/hook",                 // 6to4 around 127.0.0.1
            "http://10.0.0.5/hook",
            "http://172.16.0.1/hook",
            "http://172.31.255.255/hook",
            "http://192.168.1.1/hook",
            "http://[fd00:ec2::254]/hook",                 // AWS IPv6 metadata (unique local)
            "http://[fc00::1]/hook",
            "http://169.254.169.254/latest/meta-data/",    // cloud metadata
            "http://169.254.170.2/hook",                   // ECS task metadata
            "http://2852039166/hook",                      // 169.254.169.254 as one number
            "http://0xa9fea9fe/hook",
            "http://[fe80::1]/hook",                       // IPv6 link-local
            "http://[::ffff:169.254.169.254]/hook",
            "http://100.100.100.200/hook",                 // Alibaba Cloud metadata (carrier-grade NAT range)
            "http://100.64.0.1/hook",
            "http://192.0.0.192/hook",                     // Oracle metadata range
            "http://198.18.0.1/hook",
            "http://224.0.0.1/hook",                       // multicast
            "http://[ff02::1]/hook",
            "http://255.255.255.255/hook",                 // broadcast
            "http://240.0.0.1/hook",
    })
    void internalAddressesAreBlocked(String url) {
        assertBlocked(strict, url);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "file:///etc/passwd",
            "ftp://example.com/hook",
            "gopher://example.com/hook",
            "jar:http://example.com/x.jar!/",
            "javascript:alert(1)",
            "//example.com/hook",                          // no scheme
            "example.com/hook",
            "HTTP-not://example.com/hook",
    })
    void onlyHttpAndHttpsAreAllowed(String url) {
        assertBlocked(strict, url);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://user:pass@example.com/hook",
            "http://example.com@127.0.0.1/hook",           // looks like example.com, goes to 127.0.0.1
            "http://good.example@evil.example/hook",
    })
    void credentialsInTheUrlAreBlocked(String url) {
        assertBlocked(strict, url);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http:///hook",                                // no host
            "http://[fe80::1%25eth0]/hook",                // zone identifier
            "http://exa_mple.com/hook",                    // not a valid host: URI gives no host
    })
    void malformedHostsAreBlocked(String url) {
        assertBlocked(strict, url);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://8.8.8.8/hook",
            "https://1.1.1.1/hook",
            "https://[2606:4700:4700::1111]/hook",
            "http://93.184.216.34:8080/hook",
            "http://172.15.0.1/hook",                      // just below 172.16.0.0/12
            "http://172.32.0.1/hook",                      // just above it
            "http://100.63.255.255/hook",                  // just below 100.64.0.0/10
            "http://100.128.0.1/hook",                     // just above it
            "HTTPS://8.8.8.8/hook",                        // scheme in capitals
    })
    void publicAddressesAreAllowed(String url) {
        assertThat(strict.assertSafe(URI.create(url))).isNotNull();
    }

    @Test
    void numbersWithLeadingZerosAreReadByTheSameParserTheHttpClientUses() throws Exception {
        // Some tools read 0177.0.0.1 as octal (127.0.0.1); Java reads it as decimal (177.0.0.1). The guard asks Java,
        // and the HTTP client asks Java too, so both agree on where the request would really go.
        assertThat(strict.assertSafe(URI.create("http://0177.0.0.1/hook")))
                .isEqualTo(InetAddress.getByName("0177.0.0.1"));
    }

    @Test
    void returnsTheAddressThatWasChecked() {
        assertThat(strict.assertSafe(URI.create("https://8.8.8.8/hook")).getHostAddress()).isEqualTo("8.8.8.8");
    }

    // ------------------------------------------------------------ names, with a fake DNS

    private static SsrfGuard guardResolving(String... addresses) {
        Function<String, InetAddress[]> resolver = host -> {
            try {
                InetAddress[] result = new InetAddress[addresses.length];
                for (int i = 0; i < addresses.length; i++) {
                    result[i] = InetAddress.getByName(addresses[i]);
                }
                return result;
            } catch (UnknownHostException e) {
                throw new AssertionError(e);
            }
        };
        return new SsrfGuard(false, resolver);
    }

    @Test
    void aNameThatPointsToAPublicAddressIsAllowed() {
        assertThat(guardResolving("93.184.216.34").assertSafe(URI.create("https://hooks.example.com/x")).getHostAddress())
                .isEqualTo("93.184.216.34");
    }

    @Test
    void aNameThatPointsToAnInternalAddressIsBlocked() {
        // For example 127.0.0.1.nip.io, or metadata.google.internal.
        assertBlocked(guardResolving("127.0.0.1"), "https://totally-innocent.example.com/x");
        assertBlocked(guardResolving("169.254.169.254"), "https://metadata.google.internal/x");
    }

    @Test
    void oneInternalAddressAmongPublicOnesBlocksTheName() {
        // The client may connect to any of the addresses, so every one has to be safe.
        assertBlocked(guardResolving("93.184.216.34", "10.0.0.7"), "https://mixed.example.com/x");
        assertBlocked(guardResolving("10.0.0.7", "93.184.216.34"), "https://mixed.example.com/x");
    }

    @Test
    void aNameThatDoesNotResolveIsBlocked() {
        SsrfGuard guard = new SsrfGuard(false, host -> {
            throw new SsrfGuard.BlockedTargetException("host cannot be resolved");
        });

        assertBlocked(guard, "https://does-not-exist.example/x");
    }

    @Test
    void anEmptyAnswerFromTheResolverIsBlocked() {
        assertBlocked(new SsrfGuard(false, host -> new InetAddress[0]), "https://empty.example/x");
    }

    @Test
    void theBlockMessageSaysWhyButDoesNotRevealTheAddressItself() {
        assertThatThrownBy(() -> strict.assertSafe(URI.create("http://10.1.2.3/x")))
                .hasMessageContaining("private network")
                .hasMessageNotContaining("10.1.2.3");
    }

    // ------------------------------------------------------------ development mode

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:9090/hook", "http://127.0.0.1/hook", "http://[::1]/hook",
            "http://192.168.1.10/hook", "http://10.0.0.5/hook", "http://[fd00::1]/hook"})
    void developmentModeAllowsLoopbackAndPrivateNetworks(String url) {
        assertThat(dev.assertSafe(URI.create(url))).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://169.254.169.254/latest/meta-data/", "http://[fe80::1]/hook", "http://[::ffff:169.254.169.254]/hook",
            "http://0.0.0.0/hook", "http://224.0.0.1/hook", "http://100.100.100.200/hook", "file:///etc/passwd",
            "http://user@127.0.0.1/hook"})
    void developmentModeStillBlocksMetadataAndTheRest(String url) {
        assertBlocked(dev, url);
    }
}
