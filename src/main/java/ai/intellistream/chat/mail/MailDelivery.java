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

import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;

/**
 * Thin SMTP delivery seam over {@link JavaMailSender}, sending multipart UTF-8 (plain text + HTML)
 * messages with strict header sanitization.
 */
@Component
public class MailDelivery {

    private final ObjectProvider<JavaMailSender> mailSenderProvider;

    public MailDelivery(@Qualifier("ichatMailSender") ObjectProvider<JavaMailSender> mailSenderProvider) {
        this.mailSenderProvider = mailSenderProvider;
    }

    public boolean isAvailable() {
        return mailSenderProvider.getIfAvailable() != null;
    }

    public void send(String fromAddress,
                     String fromName,
                     String toAddress,
                     String subject,
                     String textBody,
                     String htmlBody) throws MessagingException, UnsupportedEncodingException {
        var sender = mailSenderProvider.getIfAvailable();
        if (sender == null) {
            throw new IllegalStateException("SMTP mail sender is not configured");
        }
        var mime = sender.createMimeMessage();
        var helper = new MimeMessageHelper(mime, true, StandardCharsets.UTF_8.name());
        var cleanFrom = EmailNotificationFormatter.sanitizeHeader(fromAddress);
        var cleanFromName = EmailNotificationFormatter.sanitizeHeader(fromName);
        // Strictly validate the configured From address before setting personal name so a
        // misconfigured sender is never misattributed to a recipient address error.
        InternetAddress validatedFrom;
        try {
            validatedFrom = new InternetAddress(cleanFrom, true);
        } catch (jakarta.mail.internet.AddressException ex) {
            throw new IllegalStateException("Invalid configured ichat.mail.from address", ex);
        }
        if (validatedFrom.isGroup()) {
            throw new IllegalStateException("Configured ichat.mail.from must be a single mailbox, not a group address");
        }
        if (!cleanFromName.isEmpty()) {
            validatedFrom.setPersonal(cleanFromName, StandardCharsets.UTF_8.name());
        }
        helper.setFrom(validatedFrom);
        var recipient = new InternetAddress(EmailNotificationFormatter.sanitizeHeader(toAddress), true);
        if (recipient.isGroup()) {
            throw new jakarta.mail.internet.AddressException("Group addresses are not permitted as recipients");
        }
        helper.setTo(recipient);
        helper.setSubject(EmailNotificationFormatter.sanitizeHeader(subject));
        helper.setText(textBody, htmlBody);
        // RFC 3834: mark automated notification mail so out-of-office responders do not auto-reply.
        mime.setHeader("Auto-Submitted", "auto-generated");
        sender.send(mime);
    }
}
