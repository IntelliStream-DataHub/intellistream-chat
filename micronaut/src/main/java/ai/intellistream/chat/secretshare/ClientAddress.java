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

package ai.intellistream.chat.secretshare;

import ai.intellistream.chat.config.TrustedProxyPolicy;
import io.micronaut.http.HttpRequest;
import org.jspecify.annotations.Nullable;

import java.net.InetAddress;

/**
 * Validated IPv4/IPv6 literal extraction for anonymous secret openers. Never touches DNS.
 */
public final class ClientAddress {

    private ClientAddress() {}

    static final int MAX_LENGTH = TrustedProxyPolicy.MAX_IP_LITERAL_LEN;

    public static @Nullable String literalOrNull(@Nullable String raw) {
        InetAddress parsed = TrustedProxyPolicy.parseIpLiteral(raw);
        if (parsed == null) {
            return null;
        }
        String text = parsed.getHostAddress();
        return text != null && text.length() <= MAX_LENGTH ? text : null;
    }

    /**
     * Resolves the client's IP literal, walking {@code X-Forwarded-For} right-to-left past trusted
     * reverse proxies configured via {@link TrustedProxyPolicy} ({@code ichat.proxy.trusted-cidrs})
     * only when the direct socket peer is trusted.
     */
    public static @Nullable String fromRequest(@Nullable HttpRequest<?> request) {
        return TrustedProxyPolicy.active().resolveClientIp(request);
    }
}
