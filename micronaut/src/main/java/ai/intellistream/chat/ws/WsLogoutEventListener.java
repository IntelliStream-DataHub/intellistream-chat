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

package ai.intellistream.chat.ws;

import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.ApiKeyAuthentication;
import io.micronaut.runtime.event.annotation.EventListener;
import io.micronaut.scheduling.TaskExecutors;
import io.micronaut.security.authentication.Authentication;
import io.micronaut.security.event.LogoutEvent;
import io.micronaut.websocket.CloseReason;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.ExecutorService;

/**
 * Tears down all live WebSocket connections belonging to a signing-out user on {@link LogoutEvent}
 * across every tenant row associated with the OIDC subject (or the single tenant-scoped user for
 * personal API keys). Runs off the Netty event loop and catches {@link RuntimeException} so a
 * transient DB/Hikari error never aborts sign-out or leaves the HTTP session logged in.
 */
@Singleton
public class WsLogoutEventListener {

    private static final Logger log = LoggerFactory.getLogger(WsLogoutEventListener.class);

    private final WsHub hub;
    private final UserRepository users;
    private final ExecutorService blockingExecutor;

    public WsLogoutEventListener(WsHub hub,
                                 UserRepository users,
                                 @Named(TaskExecutors.BLOCKING) ExecutorService blockingExecutor) {
        this.hub = hub;
        this.users = users;
        this.blockingExecutor = blockingExecutor;
    }

    @EventListener
    public void onLogout(LogoutEvent event) {
        if (event == null || !(event.getSource() instanceof Authentication auth)) {
            return;
        }
        try {
            blockingExecutor.execute(() -> closeForAuthentication(auth));
        } catch (RuntimeException ex) {
            log.warn("Could not schedule WebSocket logout teardown for {}: {}", auth.getName(), ex.getMessage());
        }
    }

    void closeForAuthentication(Authentication auth) {
        try {
            for (Long userId : resolveUserIds(auth)) {
                if (userId != null) {
                    hub.closeAllForUser(userId, CloseReason.NORMAL);
                }
            }
        } catch (RuntimeException ex) {
            log.warn("WebSocket logout teardown failed for {} (sign-out unaffected): {}",
                    auth.getName(), ex.getMessage());
        }
    }

    private List<Long> resolveUserIds(Authentication auth) {
        if (auth instanceof ApiKeyAuthentication apiKeyAuth) {
            return List.of(apiKeyAuth.getUserId());
        }
        Object sub = auth.getAttributes().get("sub");
        if (sub instanceof String s && !s.isBlank()) {
            return users.findAllBySubject(s).stream()
                    .map(User::id)
                    .filter(java.util.Objects::nonNull)
                    .toList();
        }
        return List.of();
    }
}
