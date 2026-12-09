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

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MailDeliveryTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<JavaMailSender> providerOf(JavaMailSender sender) {
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sender);
        return provider;
    }

    @Test
    void buildsMultipartUtf8MessageWithAutoSubmittedHeader() throws Exception {
        var realFactory = new JavaMailSenderImpl();
        var sender = mock(JavaMailSender.class);
        when(sender.createMimeMessage()).thenAnswer(inv -> realFactory.createMimeMessage());

        var delivery = new MailDelivery(providerOf(sender));
        assertThat(delivery.isAvailable()).isTrue();

        delivery.send(
                "no-reply@example.com",
                "IntelliStream Chat \u00D8",
                "bob@example.com",
                "[IntelliStream Chat] 2 unread in #general",
                "Plain text body",
                "<p>HTML body</p>");

        var captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(sender).send(captor.capture());
        var mime = captor.getValue();
        assertThat(mime.getHeader("Auto-Submitted", null)).isEqualTo("auto-generated");
        assertThat(mime.getSubject()).isEqualTo("[IntelliStream Chat] 2 unread in #general");
        assertThat(mime.getFrom()).hasSize(1);
        var from = (InternetAddress) mime.getFrom()[0];
        assertThat(from.getAddress()).isEqualTo("no-reply@example.com");
        assertThat(from.getPersonal()).isEqualTo("IntelliStream Chat \u00D8");
        assertThat(mime.getAllRecipients()).hasSize(1);
        assertThat(((InternetAddress) mime.getAllRecipients()[0]).getAddress()).isEqualTo("bob@example.com");
    }

    @Test
    void wrapsInvalidOrGroupFromAddressAsIllegalStateAndRejectsGroupRecipient() {
        var realFactory = new JavaMailSenderImpl();
        var sender = mock(JavaMailSender.class);
        when(sender.createMimeMessage()).thenAnswer(inv -> realFactory.createMimeMessage());
        var delivery = new MailDelivery(providerOf(sender));

        assertThatThrownBy(() -> delivery.send(
                "@bad-from", "App", "bob@example.com", "Subj", "text", "<p>html</p>"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ichat.mail.from");

        assertThatThrownBy(() -> delivery.send(
                "team: a@example.com, b@example.com;", "App", "bob@example.com", "Subj", "text", "<p>html</p>"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("group");

        assertThatThrownBy(() -> delivery.send(
                "no-reply@example.com", "App", "team: a@example.com, b@example.com;", "Subj", "text", "<p>html</p>"))
                .isInstanceOf(AddressException.class);

        assertThatThrownBy(() -> delivery.send(
                "no-reply@example.com", "App", "not-an-email", "Subj", "text", "<p>html</p>"))
                .isInstanceOf(AddressException.class);

        verify(sender, never()).send(any(MimeMessage.class));
    }
}
