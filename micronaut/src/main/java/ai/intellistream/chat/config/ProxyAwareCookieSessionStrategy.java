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

import io.micronaut.context.annotation.Replaces;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.MutableHttpResponse;
import io.micronaut.http.cookie.Cookie;
import io.micronaut.session.Session;
import io.micronaut.session.http.CookieHttpSessionIdGenerator;
import io.micronaut.session.http.CookieHttpSessionStrategy;
import io.micronaut.session.http.HttpSessionConfiguration;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.util.Objects;

/**
 * Replaces Micronaut's default {@link CookieHttpSessionStrategy} so the {@code SESSION} cookie is
 * marked {@code Secure} both on direct HTTPS and behind a trusted TLS-terminating reverse proxy
 * forwarding {@code X-Forwarded-Proto: https} (rightmost hop), matching Tomcat's
 * {@code RemoteIpValve} + {@code configureSessionCookie} behaviour.
 */
@Singleton
@Replaces(CookieHttpSessionStrategy.class)
public final class ProxyAwareCookieSessionStrategy extends CookieHttpSessionStrategy {

    private final CookieHttpSessionIdGenerator idGenerator;
    private final TrustedProxyPolicy trustedProxyPolicy;

    public ProxyAwareCookieSessionStrategy(HttpSessionConfiguration configuration,
                                           CookieHttpSessionIdGenerator idGenerator) {
        this(configuration, idGenerator, TrustedProxyPolicy.defaults());
    }

    @Inject
    public ProxyAwareCookieSessionStrategy(HttpSessionConfiguration configuration,
                                           CookieHttpSessionIdGenerator idGenerator,
                                           TrustedProxyPolicy trustedProxyPolicy) {
        super(configuration, idGenerator);
        this.idGenerator = idGenerator;
        this.trustedProxyPolicy = Objects.requireNonNull(trustedProxyPolicy, "trustedProxyPolicy");
    }

    @Override
    public void encodeId(HttpRequest<?> request, MutableHttpResponse<?> response, Session session) {
        HttpSessionConfiguration config = getConfiguration();
        Cookie cookie;
        if (session.isExpired()) {
            cookie = Cookie.of(config.getCookieName(), "").maxAge(0);
        } else {
            cookie = Cookie.of(config.getCookieName(), idGenerator.cookieValueFromSession(session));
            if (config.isRememberMe()) {
                cookie.maxAge(Integer.MAX_VALUE);
            } else {
                config.getCookieMaxAge().ifPresent(cookie::maxAge);
            }
        }
        cookie.httpOnly(config.isCookieHttpOnly().orElse(true));
        cookie.secure(config.isCookieSecure().orElseGet(() -> trustedProxyPolicy.isEffectivelyHttps(request)));
        config.getCookiePath().ifPresent(cookie::path);
        config.getDomainName().ifPresent(cookie::domain);
        config.getCookieSameSite().ifPresent(cookie::sameSite);
        response.cookie(cookie);
    }
}
