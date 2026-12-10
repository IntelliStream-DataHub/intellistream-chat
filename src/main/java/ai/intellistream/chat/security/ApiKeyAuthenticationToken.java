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

package ai.intellistream.chat.security;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.List;

/**
 * Spring Security {@code Authentication} representing a verified personal API key.
 *
 * <p>Deliberately carries only {@code ROLE_API_KEY} — <b>never</b> {@code ROLE_ADMIN} — even when
 * the owning user is a workspace administrator, so a leaked agent key cannot exercise admin-console
 * or workspace-wide destructive powers.
 */
public final class ApiKeyAuthenticationToken extends AbstractAuthenticationToken {

    private static final List<GrantedAuthority> AUTHORITIES =
            List.of(new SimpleGrantedAuthority("ROLE_API_KEY"));

    private final Long userId;
    private final String subject;
    private final String username;
    private final Long apiKeyId;

    public ApiKeyAuthenticationToken(Long userId, String subject, String username, Long apiKeyId) {
        super(AUTHORITIES);
        this.userId = userId;
        this.subject = subject;
        this.username = username;
        this.apiKeyId = apiKeyId;
        setAuthenticated(true);
    }

    public Long userId() { return userId; }
    public String subject() { return subject; }
    public String username() { return username; }
    public Long apiKeyId() { return apiKeyId; }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public Object getPrincipal() {
        return username;
    }

    @Override
    public String getName() {
        return username;
    }
}
