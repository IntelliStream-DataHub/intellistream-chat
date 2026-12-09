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

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailConfigurationTest {

    private static MailProperties validProps(MailSecurity security, int port) {
        var p = new MailProperties();
        p.setEnabled(true);
        p.setHost("email-smtp.eu-west-1.amazonaws.com");
        p.setPort(port);
        p.setUsername("AKIAEXAMPLE");
        p.setPassword("smtp-secret");
        p.setSecurity(security);
        p.setFrom("notifications@example.com");
        return p;
    }

    @Test
    void buildsStartTlsSenderForAwsSesPort587() {
        var props = validProps(MailSecurity.STARTTLS, 587);
        assertThatCode(props::validateIfEnabled).doesNotThrowAnyException();

        var sender = MailConfiguration.buildSender(props);
        var jm = sender.getJavaMailProperties();
        assertThat(sender.getHost()).isEqualTo("email-smtp.eu-west-1.amazonaws.com");
        assertThat(sender.getPort()).isEqualTo(587);
        assertThat(sender.getUsername()).isEqualTo("AKIAEXAMPLE");
        assertThat(sender.getPassword()).isEqualTo("smtp-secret");
        assertThat(jm.getProperty("mail.smtp.auth")).isEqualTo("true");
        assertThat(jm.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
        assertThat(jm.getProperty("mail.smtp.starttls.required")).isEqualTo("true");
        assertThat(jm.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(jm.getProperty("mail.smtp.ssl.enable")).isNull();
    }

    @Test
    void buildsImplicitSslSenderForPort465WithOptionalTrust() {
        var props = validProps(MailSecurity.SSL, 465);
        props.setSslTrust("smtp-relay.internal");

        var sender = MailConfiguration.buildSender(props);
        var jm = sender.getJavaMailProperties();
        assertThat(sender.getPort()).isEqualTo(465);
        assertThat(jm.getProperty("mail.smtp.ssl.enable")).isEqualTo("true");
        assertThat(jm.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(jm.getProperty("mail.smtp.ssl.trust")).isEqualTo("smtp-relay.internal");
        assertThat(jm.getProperty("mail.smtp.starttls.enable")).isNull();
    }

    @Test
    void buildsPlaintextNoAuthSenderForLocalDev() {
        var props = validProps(MailSecurity.NONE, 1025);
        props.setUsername("");
        props.setPassword("");

        var sender = MailConfiguration.buildSender(props);
        var jm = sender.getJavaMailProperties();
        assertThat(jm.getProperty("mail.smtp.auth")).isEqualTo("false");
        assertThat(jm.getProperty("mail.smtp.starttls.enable")).isEqualTo("false");
        assertThat(jm.getProperty("mail.smtp.ssl.enable")).isEqualTo("false");
    }

    @Test
    void rejectsMissingHostInvalidFromOrOutOfRangeDelays() {
        var missingHost = validProps(MailSecurity.STARTTLS, 587);
        missingHost.setHost("  ");
        assertThatThrownBy(missingHost::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("host");

        var crlfFrom = validProps(MailSecurity.STARTTLS, 587);
        crlfFrom.setFrom("ok@example.com\r\nBcc: evil@example.com");
        assertThatThrownBy(crlfFrom::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("from");

        var badDelay = new MailProperties();
        badDelay.setDefaultUnreadDelayMinutes(0);
        assertThatThrownBy(badDelay::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-unread-delay-minutes");

        var badRepeat = new MailProperties();
        badRepeat.setDefaultRepeatDelayMinutes(1441);
        assertThatThrownBy(badRepeat::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("default-repeat-delay-minutes");

        var malformedFrom = validProps(MailSecurity.STARTTLS, 587);
        malformedFrom.setFrom("@");
        assertThatThrownBy(malformedFrom::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("from");

        var spaceFrom = validProps(MailSecurity.STARTTLS, 587);
        spaceFrom.setFrom("bad address@example.com");
        assertThatThrownBy(spaceFrom::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("from");

        var groupFrom = validProps(MailSecurity.STARTTLS, 587);
        groupFrom.setFrom("team: a@example.com, b@example.com;");
        assertThatThrownBy(groupFrom::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("group");

        var tooFastPoll = new MailProperties();
        tooFastPoll.setPollMs(1000L);
        assertThatThrownBy(tooFastPoll::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("poll-ms");

        var badLookback = new MailProperties();
        badLookback.setMaxLookbackHours(24);
        assertThatThrownBy(badLookback::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-lookback-hours");

        badLookback.setMaxLookbackHours(25);
        assertThatThrownBy(badLookback::validateIfEnabled)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-lookback-hours");

        badLookback.setMaxLookbackHours(26);
        assertThatCode(badLookback::validateIfEnabled).doesNotThrowAnyException();
    }
}
