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

package ai.intellistream.chat.config;

import io.micronaut.http.HttpHeaders;
import io.micronaut.http.HttpRequest;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SecurityHeadersFilterTest {

    @Test
    void trustsLoopbackPrivateLinkLocalCgnatAndIpv6UlaButRejectsPublicAddresses() throws Exception {
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("127.0.0.1"))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("::1"))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByAddress(new byte[]{10, 0, 0, 5}))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByAddress(new byte[]{(byte) 192, (byte) 168, 1, 10}))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("169.254.1.5"))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("100.64.0.1"))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("100.127.255.254"))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("fc00::1"))).isTrue();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("fd12:3456::1"))).isTrue();

        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("100.63.255.255"))).isFalse();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("100.128.0.1"))).isFalse();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("203.0.113.42"))).isFalse();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("198.51.100.7"))).isFalse();
        assertThat(SecurityHeadersFilter.isTrustedProxy(InetAddress.getByName("2001:db8::1"))).isFalse();
    }

    @Test
    void isEffectivelyHttpsRejectsPublicSpoofingAndNonHttpsHeaders() throws Exception {
        assertThat(SecurityHeadersFilter.isEffectivelyHttps(mockRequest(true, "203.0.113.42", null)))
                .isTrue();
        assertThat(SecurityHeadersFilter.isEffectivelyHttps(mockRequest(false, "127.0.0.1", "https")))
                .isTrue();
        assertThat(SecurityHeadersFilter.isEffectivelyHttps(mockRequest(false, "100.64.1.2", "HTTPS")))
                .isTrue();
        assertThat(SecurityHeadersFilter.isEffectivelyHttps(mockRequest(false, "fd00::5", "https")))
                .isTrue();

        // Public peer spoofing X-Forwarded-Proto: https must NOT be trusted.
        assertThat(SecurityHeadersFilter.isEffectivelyHttps(mockRequest(false, "203.0.113.42", "https")))
                .isFalse();
        // Missing header or non-https value from trusted proxy must NOT trigger HSTS.
        assertThat(SecurityHeadersFilter.isEffectivelyHttps(mockRequest(false, "127.0.0.1", null)))
                .isFalse();
        assertThat(SecurityHeadersFilter.isEffectivelyHttps(mockRequest(false, "127.0.0.1", "http")))
                .isFalse();
    }

    @Test
    void extractsKeycloakOriginCleanlyWithOrWithoutPort() {
        assertThat(SecurityHeadersFilter.originOf("http://localhost:8081/realms/ichat-realm"))
                .isEqualTo("http://localhost:8081");
        assertThat(SecurityHeadersFilter.originOf("https://sso.example.com/realms/ichat-realm"))
                .isEqualTo("https://sso.example.com");
        assertThat(SecurityHeadersFilter.originOf("")).isEmpty();
        assertThat(SecurityHeadersFilter.originOf("not a uri")).isEmpty();
    }

    private static HttpRequest<?> mockRequest(boolean secure, String remoteIp, String forwardedProto)
            throws Exception {
        HttpRequest<?> req = mock(HttpRequest.class);
        HttpHeaders headers = mock(HttpHeaders.class);
        when(req.isSecure()).thenReturn(secure);
        when(req.getHeaders()).thenReturn(headers);
        when(headers.get("X-Forwarded-Proto")).thenReturn(forwardedProto);
        when(req.getRemoteAddress()).thenReturn(new InetSocketAddress(InetAddress.getByName(remoteIp), 44321));
        return req;
    }
}
