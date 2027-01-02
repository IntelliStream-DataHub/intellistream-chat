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

package ai.intellistream.chat.mail;

import io.micronaut.scheduling.annotation.Scheduled;
import jakarta.inject.Singleton;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;

@Singleton
public class UnreadEmailNotificationScheduler {

    private static final Logger log = LoggerFactory.getLogger(UnreadEmailNotificationScheduler.class);

    private final MailProperties properties;
    private final UnreadEmailNotificationService service;

    public UnreadEmailNotificationScheduler(MailProperties properties,
                                            UnreadEmailNotificationService service) {
        this.properties = properties;
        this.service = service;
    }

    @Scheduled(fixedDelay = "${ichat.mail.poll-ms:60000}ms",
               initialDelay = "${ichat.mail.poll-ms:60000}ms")
    public void sweep() {
        if (!properties.isEnabled() || !properties.isSchedulerEnabled()) {
            return;
        }
        try {
            int sent = service.sendDueNotifications(Instant.now());
            if (sent > 0) {
                log.debug("Sent {} unread email notification(s)", sent);
            }
        } catch (RuntimeException ex) {
            log.warn("Unread email notification sweep failed", ex);
        }
    }
}
