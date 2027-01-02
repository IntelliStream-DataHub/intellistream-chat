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

package ai.intellistream.chat.moderation;

import ai.intellistream.chat.domain.User;
import io.micronaut.context.event.StartupEvent;
import io.micronaut.data.jdbc.runtime.JdbcOperations;
import io.micronaut.runtime.event.annotation.EventListener;
import io.micronaut.transaction.SynchronousTransactionManager;
import jakarta.annotation.PreDestroy;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lock-free in-memory set of suspended accounts keyed by both domain user id (for WebSocket frames)
 * and OIDC subject (for HTTP filters), seeded fail-fast from Postgres on {@link StartupEvent}
 * before the HTTP server accepts traffic.
 */
@Singleton
public class SuspensionRegistry {

    private static final Logger log = LoggerFactory.getLogger(SuspensionRegistry.class);

    private final Set<Long> suspendedIds = ConcurrentHashMap.newKeySet();
    private final Set<String> suspendedSubjects = ConcurrentHashMap.newKeySet();
    private volatile boolean anySuspended = false;
    private long mutationGeneration = 0L;

    private final SynchronousTransactionManager<Connection> txManager;
    private final JdbcOperations jdbc;

    public SuspensionRegistry(SynchronousTransactionManager<Connection> txManager,
                              JdbcOperations jdbc) {
        this.txManager = txManager;
        this.jdbc = jdbc;
    }

    @EventListener
    public void onStartup(StartupEvent event) {
        seedFromDatabase();
    }

    public void seedFromDatabase() {
        long startGeneration;
        synchronized (this) {
            startGeneration = mutationGeneration;
        }
        // Read from primary (executeWrite) so startup neither depends on an optional read replica
        // being reachable nor misses a freshly-issued ban due to replication lag.
        int loaded = txManager.executeWrite(status -> jdbc.prepareStatement(
                "SELECT id, subject FROM users WHERE suspended_at IS NOT NULL",
                ps -> {
                    Set<Long> freshIds = new HashSet<>();
                    Set<String> freshSubjects = new HashSet<>();
                    try (var rs = ps.executeQuery()) {
                        while (rs.next()) {
                            freshIds.add(rs.getLong("id"));
                            String subject = rs.getString("subject");
                            if (subject != null) {
                                freshSubjects.add(subject);
                            }
                        }
                    }
                    synchronized (this) {
                        // Add before retaining so concurrently checked suspended accounts are never
                        // transiently absent during a reload. Only prune entries when no concurrent
                        // suspend()/unsuspend() landed while the snapshot query was in flight.
                        suspendedIds.addAll(freshIds);
                        suspendedSubjects.addAll(freshSubjects);
                        if (mutationGeneration == startGeneration) {
                            suspendedIds.retainAll(freshIds);
                            suspendedSubjects.retainAll(freshSubjects);
                        } else {
                            log.debug("Skipping suspension prune on reload due to concurrent mutation");
                        }
                        anySuspended = !suspendedIds.isEmpty();
                    }
                    return freshIds.size();
                }));
        if (loaded > 0) {
            log.info("Suspension enforcement active for {} account(s)", loaded);
        }
    }

    public synchronized void suspend(User user) {
        if (user == null || user.id() == null) return;
        mutationGeneration++;
        suspendedIds.add(user.id());
        if (user.subject() != null) suspendedSubjects.add(user.subject());
        anySuspended = true;
    }

    public synchronized void unsuspend(User user) {
        if (user == null || user.id() == null) return;
        mutationGeneration++;
        suspendedIds.remove(user.id());
        if (user.subject() != null) suspendedSubjects.remove(user.subject());
        anySuspended = !suspendedIds.isEmpty();
    }

    public boolean anySuspended() {
        return anySuspended;
    }

    public boolean isSuspended(Long userId) {
        return anySuspended && userId != null && suspendedIds.contains(userId);
    }

    public boolean isSuspendedSubject(String subject) {
        return anySuspended && subject != null && suspendedSubjects.contains(subject);
    }

    public synchronized void clear() {
        mutationGeneration++;
        suspendedIds.clear();
        suspendedSubjects.clear();
        anySuspended = false;
    }

    @PreDestroy
    void logOnShutdown() {
        if (anySuspended) {
            log.info("Shutting down with {} suspended account(s); reloaded from database at startup",
                    suspendedIds.size());
        }
    }
}
