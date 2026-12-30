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

import jakarta.inject.Singleton;
import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Direct Jakarta Mail SMTP delivery seam supporting STARTTLS, implicit SSL, and plaintext dev
 * relays with UTF-8 multipart/alternative (plain + HTML) bodies and RFC 3834 {@code Auto-Submitted}.
 */
@Singleton
public class MailDelivery {

    private static final Logger log = LoggerFactory.getLogger(MailDelivery.class);

    private final @Nullable Session session;

    public MailDelivery(MailProperties props) {
        if (props.isEnabled()) {
            this.session = buildSession(props);
            log.info("Unread-message email notifications enabled: smtp={}:{}, security={}, from={}, "
                            + "defaultUnreadDelay={}m, defaultRepeatDelay={}m",
                    props.getHost(), props.getPort(), props.getSecurity(), props.getFrom(),
                    props.getDefaultUnreadDelayMinutes(), props.getDefaultRepeatDelayMinutes());
        } else {
            this.session = null;
        }
    }

    public boolean isAvailable() {
        return session != null;
    }

    static Session buildSession(MailProperties props) {
        boolean hasAuth = props.getUsername() != null && !props.getUsername().isBlank();
        Properties p = new Properties();
        p.put("mail.transport.protocol", "smtp");
        p.put("mail.smtp.host", props.getHost().trim());
        p.put("mail.smtp.port", Integer.toString(props.getPort()));
        p.put("mail.smtp.auth", Boolean.toString(hasAuth));
        p.put("mail.smtp.connectiontimeout", Integer.toString(props.getConnectTimeoutMs()));
        p.put("mail.smtp.timeout", Integer.toString(props.getReadTimeoutMs()));
        p.put("mail.smtp.writetimeout", Integer.toString(props.getWriteTimeoutMs()));
        switch (props.getSecurity()) {
            case STARTTLS -> {
                p.put("mail.smtp.starttls.enable", "true");
                p.put("mail.smtp.starttls.required", "true");
                p.put("mail.smtp.ssl.checkserveridentity", "true");
                p.put("mail.smtp.ssl.protocols", "TLSv1.3 TLSv1.2");
            }
            case SSL -> {
                p.put("mail.smtp.ssl.enable", "true");
                p.put("mail.smtp.ssl.checkserveridentity", "true");
                p.put("mail.smtp.ssl.protocols", "TLSv1.3 TLSv1.2");
            }
            case NONE -> {
                p.put("mail.smtp.starttls.enable", "false");
                p.put("mail.smtp.ssl.enable", "false");
            }
        }
        if (props.getSslTrust() != null && !props.getSslTrust().isBlank()) {
            p.put("mail.smtp.ssl.trust", props.getSslTrust().trim());
        }
        if (hasAuth) {
            String user = props.getUsername();
            String pass = props.getPassword() == null ? "" : props.getPassword();
            return Session.getInstance(p, new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(user, pass);
                }
            });
        }
        return Session.getInstance(p);
    }

    public void send(String fromAddress,
                     @Nullable String fromName,
                     String toAddress,
                     String subject,
                     String textBody,
                     String htmlBody) throws MessagingException, UnsupportedEncodingException {
        if (session == null) {
            throw new IllegalStateException("SMTP mail sender is not configured");
        }
        var mime = new MimeMessage(session);
        var cleanFrom = EmailNotificationFormatter.sanitizeHeader(fromAddress);
        var cleanFromName = EmailNotificationFormatter.sanitizeHeader(fromName);
        InternetAddress validatedFrom;
        try {
            validatedFrom = new InternetAddress(cleanFrom, true);
        } catch (AddressException ex) {
            throw new IllegalStateException("Invalid configured ichat.mail.from address", ex);
        }
        if (validatedFrom.isGroup()) {
            throw new IllegalStateException("Configured ichat.mail.from must be a single mailbox, not a group address");
        }
        if (!cleanFromName.isEmpty()) {
            validatedFrom.setPersonal(cleanFromName, StandardCharsets.UTF_8.name());
        }
        mime.setFrom(validatedFrom);

        var recipient = new InternetAddress(EmailNotificationFormatter.sanitizeHeader(toAddress), true);
        if (recipient.isGroup()) {
            throw new AddressException("Group addresses are not permitted as recipients");
        }
        mime.setRecipient(Message.RecipientType.TO, recipient);
        mime.setSubject(EmailNotificationFormatter.sanitizeHeader(subject), StandardCharsets.UTF_8.name());
        mime.setSentDate(new java.util.Date());

        var multipart = new MimeMultipart("alternative");
        var textPart = new MimeBodyPart();
        textPart.setText(textBody, StandardCharsets.UTF_8.name(), "plain");
        multipart.addBodyPart(textPart);
        var htmlPart = new MimeBodyPart();
        htmlPart.setText(htmlBody, StandardCharsets.UTF_8.name(), "html");
        multipart.addBodyPart(htmlPart);
        mime.setContent(multipart);
        mime.setHeader("Auto-Submitted", "auto-generated");
        Transport.send(mime);
    }
}
