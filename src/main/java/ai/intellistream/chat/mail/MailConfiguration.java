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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Configures the SMTP {@link JavaMailSender} when {@code ichat.mail.enabled=true}.
 *
 * <p>Supports STARTTLS (e.g. AWS SES SMTP port 587 with mandatory TLS upgrade and server-identity
 * verification), implicit SSL/TLS (SMTPS port 465), and plaintext (local dev relays). When
 * disabled, no mail sender bean is created and no outbound connections are attempted.
 */
@Configuration
@EnableConfigurationProperties(MailProperties.class)
public class MailConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MailConfiguration.class);

    public MailConfiguration(MailProperties properties) {
        properties.validateIfEnabled();
    }

    @Bean("ichatMailSender")
    @ConditionalOnProperty(prefix = "ichat.mail", name = "enabled", havingValue = "true")
    public JavaMailSender ichatMailSender(MailProperties props) {
        var sender = buildSender(props);
        log.info("Unread-message email notifications enabled: smtp={}:{}, security={}, from={}, "
                        + "defaultUnreadDelay={}m, defaultRepeatDelay={}m",
                props.getHost(), props.getPort(), props.getSecurity(), props.getFrom(),
                props.getDefaultUnreadDelayMinutes(), props.getDefaultRepeatDelayMinutes());
        return sender;
    }

    /** Build a configured {@link JavaMailSenderImpl}; package-private for unit tests. */
    static JavaMailSenderImpl buildSender(MailProperties props) {
        var sender = new JavaMailSenderImpl();
        sender.setHost(props.getHost().trim());
        sender.setPort(props.getPort());
        sender.setDefaultEncoding(StandardCharsets.UTF_8.name());

        boolean hasAuth = props.getUsername() != null && !props.getUsername().isBlank();
        if (hasAuth) {
            sender.setUsername(props.getUsername());
            sender.setPassword(props.getPassword() == null ? "" : props.getPassword());
        }

        Properties javaMail = new Properties();
        javaMail.put("mail.transport.protocol", "smtp");
        javaMail.put("mail.smtp.auth", Boolean.toString(hasAuth));
        javaMail.put("mail.smtp.connectiontimeout", Integer.toString(props.getConnectTimeoutMs()));
        javaMail.put("mail.smtp.timeout", Integer.toString(props.getReadTimeoutMs()));
        javaMail.put("mail.smtp.writetimeout", Integer.toString(props.getWriteTimeoutMs()));

        switch (props.getSecurity()) {
            case STARTTLS -> {
                javaMail.put("mail.smtp.starttls.enable", "true");
                javaMail.put("mail.smtp.starttls.required", "true");
                javaMail.put("mail.smtp.ssl.checkserveridentity", "true");
                javaMail.put("mail.smtp.ssl.protocols", "TLSv1.3 TLSv1.2");
            }
            case SSL -> {
                javaMail.put("mail.smtp.ssl.enable", "true");
                javaMail.put("mail.smtp.ssl.checkserveridentity", "true");
                javaMail.put("mail.smtp.ssl.protocols", "TLSv1.3 TLSv1.2");
            }
            case NONE -> {
                javaMail.put("mail.smtp.starttls.enable", "false");
                javaMail.put("mail.smtp.ssl.enable", "false");
            }
        }
        if (props.getSslTrust() != null && !props.getSslTrust().isBlank()) {
            javaMail.put("mail.smtp.ssl.trust", props.getSslTrust().trim());
        }

        sender.setJavaMailProperties(javaMail);
        return sender;
    }
}
