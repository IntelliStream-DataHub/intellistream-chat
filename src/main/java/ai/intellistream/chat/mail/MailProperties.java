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

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for outbound SMTP unread-message email notifications ({@code ichat.mail.*}).
 *
 * <p>Works with AWS SES's SMTP endpoint ({@code email-smtp.<region>.amazonaws.com}, port 587
 * STARTTLS or port 465 implicit SSL/TLS) as well as any standard SMTP server. SMTP connection,
 * sender, subject, base-url, and default delay fields may be supplied through
 * {@code application.yml}, environment variables, or HashiCorp Vault / OpenBao
 * (via {@code VaultEnvironmentPostProcessor}'s {@code mail.*} keys).
 */
@ConfigurationProperties(prefix = "ichat.mail")
public class MailProperties {

    public static final int MIN_DELAY_MINUTES = 1;
    public static final int MAX_DELAY_MINUTES = 1440;
    public static final int DEFAULT_UNREAD_DELAY_MINUTES = 15;
    public static final int DEFAULT_REPEAT_DELAY_MINUTES = 120;
    public static final String DEFAULT_SUBJECT = "[{app}] {count} unread in #{channel}";

    private boolean enabled = false;
    private String host = "";
    private int port = 587;
    private String username = "";
    private String password = "";
    private MailSecurity security = MailSecurity.STARTTLS;
    private String sslTrust = "";
    private String from = "";
    private String fromName = "";
    private String subject = DEFAULT_SUBJECT;
    private String baseUrl = "";
    private boolean requireVerifiedEmail = true;
    private int defaultUnreadDelayMinutes = DEFAULT_UNREAD_DELAY_MINUTES;
    private int defaultRepeatDelayMinutes = DEFAULT_REPEAT_DELAY_MINUTES;
    private int maxSnippets = 5;
    private long pollMs = 60_000L;
    private boolean schedulerEnabled = true;
    private int batchSize = 100;
    private int maxLookbackHours = 48;
    private int connectTimeoutMs = 10_000;
    private int readTimeoutMs = 10_000;
    private int writeTimeoutMs = 10_000;

    /**
     * Validate configuration loudly at startup when mail notifications are enabled, so a missing
     * host/from address or out-of-range default fails fast rather than silently dropping emails.
     */
    public void validateIfEnabled() {
        validateDelay("ichat.mail.default-unread-delay-minutes", defaultUnreadDelayMinutes);
        validateDelay("ichat.mail.default-repeat-delay-minutes", defaultRepeatDelayMinutes);
        if (pollMs < 5_000L) {
            throw new IllegalStateException("ichat.mail.poll-ms must be at least 5000 ms, got " + pollMs);
        }
        if (maxLookbackHours < 26) {
            throw new IllegalStateException(
                    "ichat.mail.max-lookback-hours must be at least 26 hours (to allow the 24h maximum wait delay), got "
                            + maxLookbackHours);
        }
        if (!enabled) return;
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("ichat.mail.enabled=true but ichat.mail.host is blank");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalStateException("ichat.mail.port must be between 1 and 65535, got " + port);
        }
        if (from == null || from.isBlank() || containsCrlf(from)) {
            throw new IllegalStateException(
                    "ichat.mail.enabled=true but ichat.mail.from is missing or invalid");
        }
        try {
            var parsedFrom = new jakarta.mail.internet.InternetAddress(from.trim(), true);
            if (parsedFrom.isGroup()) {
                throw new IllegalStateException(
                        "ichat.mail.enabled=true but ichat.mail.from must be a single mailbox, not a group address");
            }
        } catch (jakarta.mail.internet.AddressException ex) {
            throw new IllegalStateException(
                    "ichat.mail.enabled=true but ichat.mail.from is not a valid email address: " + ex.getMessage(), ex);
        }
        if (security == null) {
            throw new IllegalStateException("ichat.mail.security must be STARTTLS, SSL, or NONE");
        }
    }

    private static void validateDelay(String property, int minutes) {
        if (minutes < MIN_DELAY_MINUTES || minutes > MAX_DELAY_MINUTES) {
            throw new IllegalStateException(property + " must be between "
                    + MIN_DELAY_MINUTES + " and " + MAX_DELAY_MINUTES + " minutes, got " + minutes);
        }
    }

    private static boolean containsCrlf(String value) {
        return value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getHost() { return host; }
    public void setHost(String host) { this.host = host; }

    public int getPort() { return port; }
    public void setPort(int port) { this.port = port; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }

    public MailSecurity getSecurity() { return security; }
    public void setSecurity(MailSecurity security) { this.security = security == null ? MailSecurity.STARTTLS : security; }

    public String getSslTrust() { return sslTrust; }
    public void setSslTrust(String sslTrust) { this.sslTrust = sslTrust; }

    public String getFrom() { return from; }
    public void setFrom(String from) { this.from = from; }

    public String getFromName() { return fromName; }
    public void setFromName(String fromName) { this.fromName = fromName; }

    public String getSubject() { return subject; }
    public void setSubject(String subject) { this.subject = subject; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }

    public boolean isRequireVerifiedEmail() { return requireVerifiedEmail; }
    public void setRequireVerifiedEmail(boolean requireVerifiedEmail) {
        this.requireVerifiedEmail = requireVerifiedEmail;
    }

    public int getDefaultUnreadDelayMinutes() { return defaultUnreadDelayMinutes; }
    public void setDefaultUnreadDelayMinutes(int defaultUnreadDelayMinutes) {
        this.defaultUnreadDelayMinutes = defaultUnreadDelayMinutes;
    }

    public int getDefaultRepeatDelayMinutes() { return defaultRepeatDelayMinutes; }
    public void setDefaultRepeatDelayMinutes(int defaultRepeatDelayMinutes) {
        this.defaultRepeatDelayMinutes = defaultRepeatDelayMinutes;
    }

    public int getMaxSnippets() { return Math.max(1, Math.min(20, maxSnippets)); }
    public void setMaxSnippets(int maxSnippets) { this.maxSnippets = maxSnippets; }

    public long getPollMs() { return Math.max(5_000L, pollMs); }
    public void setPollMs(long pollMs) { this.pollMs = pollMs; }

    public boolean isSchedulerEnabled() { return schedulerEnabled; }
    public void setSchedulerEnabled(boolean schedulerEnabled) { this.schedulerEnabled = schedulerEnabled; }

    public int getBatchSize() { return Math.max(1, Math.min(1000, batchSize)); }
    public void setBatchSize(int batchSize) { this.batchSize = batchSize; }

    public int getMaxLookbackHours() { return Math.max(26, maxLookbackHours); }
    public void setMaxLookbackHours(int maxLookbackHours) { this.maxLookbackHours = maxLookbackHours; }

    public int getConnectTimeoutMs() { return Math.max(1_000, connectTimeoutMs); }
    public void setConnectTimeoutMs(int connectTimeoutMs) { this.connectTimeoutMs = connectTimeoutMs; }

    public int getReadTimeoutMs() { return Math.max(1_000, readTimeoutMs); }
    public void setReadTimeoutMs(int readTimeoutMs) { this.readTimeoutMs = readTimeoutMs; }

    public int getWriteTimeoutMs() { return Math.max(1_000, writeTimeoutMs); }
    public void setWriteTimeoutMs(int writeTimeoutMs) { this.writeTimeoutMs = writeTimeoutMs; }
}
