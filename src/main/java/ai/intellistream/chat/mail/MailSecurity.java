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

/**
 * Transport security mode for the outbound SMTP connection.
 *
 * <ul>
 *   <li>{@link #STARTTLS} — Explicit TLS upgrade (RFC 3207, typically port 587, required on AWS
 *       SES SMTP submission ports). Enforces {@code starttls.required=true} so connections never
 *       silently downgrade to cleartext.</li>
 *   <li>{@link #SSL} — Implicit SSL/TLS from the first byte (SMTPS, typically port 465 on AWS SES
 *       and modern mail relays).</li>
 *   <li>{@link #NONE} — Plaintext SMTP without TLS; intended only for local development relays such
 *       as Mailpit / MailHog.</li>
 * </ul>
 */
public enum MailSecurity {
    STARTTLS,
    SSL,
    NONE
}
