/*
 * Copyright 2026 IntelliStream AS
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.intellistream.chat.linkpreview;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifies {@link OutboundUrlGuard} refuses non-http(s) schemes, embedded credentials, internal
 * hostnames, and every private/loopback/link-local/CGNAT/ULA/IPv4-mapped/6to4/Teredo/multicast
 * address while permitting public IPv4 and IPv6 literals.
 */
class OutboundUrlGuardTest {

    private final OutboundUrlGuard guard = new OutboundUrlGuard(false);

    @Test
    void refusesDangerousSchemesCredentialsAndForbiddenIps() {
        List<String> forbidden = List.of(
                "file:///etc/passwd",
                "ftp://example.com/file",
                "gopher://127.0.0.1:70/",
                "javascript:alert(1)",
                "https://user:pass@93.184.216.34/",
                "http://127.0.0.1:8080/",
                "http://10.0.0.1/",
                "http://172.16.0.1/",
                "http://192.168.1.1/",
                "http://169.254.169.254/latest/meta-data/",
                "http://100.64.0.1/",
                "http://0.0.0.0/",
                "http://224.0.0.1/",
                "http://198.18.0.1/",
                "http://240.0.0.1/",
                "http://[::1]/",
                "http://[fc00::1]/",
                "http://[fd12:3456::1]/",
                "http://[fe80::1]/",
                "http://[::ffff:127.0.0.1]/",
                "http://[::ffff:169.254.169.254]/",
                "http://[64:ff9b::1]/",
                "http://[64:ff9b::169.254.169.254]/",
                "http://[64:ff9b:1::1]/",
                "http://[::ffff:0:0:1]/",
                "http://[::ffff:0:127.0.0.1]/",
                "http://[100::1]/",
                "http://[2002:7f00:1::]/",
                "http://[2001:0:4136:e378::1]/"
        );
        for (String url : forbidden) {
            assertThatThrownBy(() -> guard.check(URI.create(url)))
                    .as("Expected SSRF guard to refuse %s", url)
                    .isInstanceOf(OutboundUrlGuard.RefusedException.class);
        }
    }

    @Test
    void refusesInternalHostnamesByRuleRatherThanDnsFailure() {
        for (String url : List.of(
                "http://localhost/admin",
                "http://localhost./admin",
                "http://app.localhost/secret",
                "http://printer.local/",
                "http://metadata.google.internal/computeMetadata/v1/")) {
            assertThatThrownBy(() -> guard.check(URI.create(url)))
                    .as("Expected hostname rule to refuse %s before DNS", url)
                    .isInstanceOf(OutboundUrlGuard.RefusedException.class)
                    .hasMessageContaining("host not allowed");
        }
    }

    @Test
    void allowsPublicIpv4AndIpv6Literals() {
        assertThatCode(() -> guard.check(URI.create("https://93.184.216.34/page")))
                .doesNotThrowAnyException();
        assertThatCode(() -> guard.check(URI.create("https://[2606:2800:220:1:248:1893:25c8:1946]/page")))
                .doesNotThrowAnyException();
    }

    @Test
    void loopbackFlagPermitsOnlyLoopbackAndStillRefusesPrivateOrMetadata() throws Exception {
        var devGuard = new OutboundUrlGuard(true);
        assertThat(devGuard.forbiddenReason(InetAddress.ofLiteral("127.0.0.1"))).isNull();
        assertThat(devGuard.forbiddenReason(InetAddress.ofLiteral("169.254.169.254"))).isEqualTo("link-local");
        assertThat(devGuard.forbiddenReason(InetAddress.ofLiteral("10.0.0.1"))).isEqualTo("private");
    }
}
