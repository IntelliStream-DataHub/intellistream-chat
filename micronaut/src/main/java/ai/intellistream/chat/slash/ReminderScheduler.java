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

package ai.intellistream.chat.slash;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.Reminder;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ChannelRepository;
import ai.intellistream.chat.repository.ReminderRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.service.DirectNoticeService;
import io.micronaut.scheduling.annotation.Scheduled;
import io.micronaut.transaction.SynchronousTransactionManager;
import io.micronaut.transaction.TransactionDefinition;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.time.Instant;
import java.util.List;

@Singleton
public class ReminderScheduler {

    private static final Logger log = LoggerFactory.getLogger(ReminderScheduler.class);
    private static final int MAX_DUE_PER_TICK = 200;

    private final ReminderRepository repo;
    private final UserRepository users;
    private final ChannelRepository channels;
    private final DirectNoticeService notices;
    private final SynchronousTransactionManager<Connection> txManager;

    public ReminderScheduler(ReminderRepository repo,
                             UserRepository users,
                             ChannelRepository channels,
                             DirectNoticeService notices,
                             SynchronousTransactionManager<Connection> txManager) {
        this.repo = repo;
        this.users = users;
        this.channels = channels;
        this.notices = notices;
        this.txManager = txManager;
    }

    @Scheduled(fixedDelay = "${ichat.reminders.poll-ms:30000}ms")
    public int fireDue() {
        return runOnce(Instant.now());
    }

    public int runOnce(Instant now) {
        List<Long> dueIds = txManager.executeRead(status ->
                repo.findDueIds(now, MAX_DUE_PER_TICK));
        if (dueIds.isEmpty()) return 0;
        int fired = 0;
        for (var id : dueIds) {
            try {
                boolean didFire = Boolean.TRUE.equals(txManager.execute(
                        TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                        status -> fireOne(id, now)));
                if (didFire) fired++;
            } catch (RuntimeException e) {
                log.warn("Reminder {} failed to fire and will be skipped", id, e);
                try {
                    txManager.execute(
                            TransactionDefinition.of(TransactionDefinition.Propagation.REQUIRES_NEW),
                            status -> {
                                repo.markFired(id, now);
                                return null;
                            });
                } catch (RuntimeException markEx) {
                    log.warn("Also failed to mark reminder {} fired; will retry next cycle", id, markEx);
                }
            }
        }
        return fired;
    }

    private boolean fireOne(Long reminderId, Instant now) {
        var r = repo.findById(reminderId).orElse(null);
        if (r == null || r.firedAt() != null) return false;
        long marked = repo.markFired(reminderId, now);
        if (marked == 0) return false;
        User creator = users.findById(r.creatorId()).orElse(null);
        Channel channel = channels.findById(r.channelId()).orElse(null);
        if (creator == null || channel == null) return false;
        User recipient = r.targetId() == null
                ? creator
                : users.findById(r.targetId()).orElse(creator);
        notices.deliver(creator, recipient, bodyFor(r, channel, creator, recipient));
        return true;
    }

    static String bodyFor(Reminder r, Channel channel, User creator, User recipient) {
        var from = recipient.id().equals(creator.id())
                ? "⏰ Reminder"
                : "⏰ Reminder from @" + creator.username();
        var rendered = from + " (set in #" + channel.slug() + "): " + r.body();
        return rendered.length() <= 8000 ? rendered : rendered.substring(0, 7999) + "…";
    }
}
