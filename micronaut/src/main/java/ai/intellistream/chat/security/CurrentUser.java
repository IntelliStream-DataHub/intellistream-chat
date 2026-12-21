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

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.UserService;
import io.micronaut.security.authentication.Authentication;
import jakarta.inject.Singleton;

/**
 * Single bridge between Micronaut Security {@link Authentication} (OIDC session, Bearer JWT, or
 * {@link ApiKeyAuthentication}) and the domain {@link User} row, with DB-level suspension backstop.
 */
@Singleton
public class CurrentUser {

    private final UserService userService;
    private final UserRepository users;

    public CurrentUser(UserService userService, UserRepository users) {
        this.userService = userService;
        this.users = users;
    }

    public User resolve(Authentication auth) {
        if (auth == null) {
            throw new UnauthenticatedException("Authentication required");
        }
        User user;
        if (auth instanceof ApiKeyAuthentication apiKeyAuth) {
            user = users.findById(apiKeyAuth.getUserId())
                    .orElseThrow(() -> new AccessDeniedException("API key owner not found"));
        } else {
            var claims = claimsOf(auth);
            user = userService.findUnchanged(claims).orElseGet(() -> userService.upsert(claims));
        }
        if (user.isSuspended()) {
            throw new AccountSuspendedException(user.username());
        }
        return user;
    }

    public static boolean isWorkspaceAdmin(Authentication auth) {
        return auth != null
                && !(auth instanceof ApiKeyAuthentication)
                && auth.getRoles().contains(KeycloakRolesFinder.ROLE_ADMIN);
    }

    public static UserService.ClaimView claimsOf(Authentication auth) {
        var attrs = auth.getAttributes();
        String subject = stringAttr(attrs.get("sub"));
        if (subject == null || subject.isBlank()) {
            // Fail closed: never key identity or verified-email linking on auth.getName(), which
            // may hold an editable preferred_username rather than an immutable OIDC subject.
            throw new UnauthenticatedException("Missing immutable subject claim");
        }
        String email = stringAttr(attrs.get("email"));
        // Match Spring's exact fallback chain: preferred_username -> email -> subject, then sanitize.
        String rawCandidate = firstNonBlank(stringAttr(attrs.get("preferred_username")), email, subject);
        String username = UserService.sanitizeUsername(rawCandidate, subject);
        boolean emailVerified = Boolean.TRUE.equals(attrs.get("email_verified"));
        String displayName = firstNonBlank(stringAttr(attrs.get("name")), username);
        boolean admin = isWorkspaceAdmin(auth);
        return new UserService.ClaimView(subject, username, email, emailVerified, displayName, admin);
    }

    private static String stringAttr(Object value) {
        if (value == null) return null;
        String s = value.toString();
        return s.isBlank() ? null : s;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }
}
