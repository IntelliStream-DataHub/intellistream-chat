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

package ai.intellistream.chat.security;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class CsrfMultipartUnitTest {

    @Test
    void extractsCsrfTokenFromMultipartBodyWithBinaryFilePartAndQuotedBoundary() {
        String boundary = CsrfProtectionFilter.extractBoundary(
                "multipart/form-data; charset=utf-8; boundary=\"----TestBound123\"");
        assertThat(boundary).isEqualTo("----TestBound123");

        byte[] payload = ("------TestBound123\r\n"
                + "Content-Disposition: form-data; name=\"logo\"; filename=\"a.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n"
                + "\u0089PNG\r\n\u001a\nBINARY\r\n"
                + "------TestBound123\r\n"
                + "Content-Disposition: form-data; name=\"_csrf\"\r\n\r\n"
                + "tok-abc-123\r\n"
                + "------TestBound123--\r\n").getBytes(StandardCharsets.ISO_8859_1);
        assertThat(CsrfProtectionFilter.extractMultipartCsrf(payload, boundary)).isEqualTo("tok-abc-123");

        byte[] missing = ("------TestBound123\r\n"
                + "Content-Disposition: form-data; name=_csrf_extra\r\n\r\nwrong\r\n"
                + "------TestBound123--\r\n").getBytes(StandardCharsets.ISO_8859_1);
        assertThat(CsrfProtectionFilter.extractMultipartCsrf(missing, boundary)).isNull();
    }

    @Test
    void sameOriginPriorToLoginRejectsOffOriginProtocolRelativeMalformedAndApiTargets() {
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/channels")).isEqualTo("/channels");
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/channels/42?m=7")).isEqualTo("/channels/42?m=7");
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/s/AbCdEfGhIjKlMnOpQrSt01/sign-in"))
                .isEqualTo("/s/AbCdEfGhIjKlMnOpQrSt01/sign-in");
        String commaTarget = "/search?q=deploy,rollback;v2";
        String enc = SameOriginPriorToLoginPersistence.encodeTarget(commaTarget);
        assertThat(enc).doesNotContain(",").doesNotContain(";");
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget(
                SameOriginPriorToLoginPersistence.decodeTarget(enc))).isEqualTo(commaTarget);
        assertThat(SameOriginPriorToLoginPersistence.decodeTarget("!!!not-base64!!!")).isNull();

        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("https://evil.example/phish")).isNull();
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("//evil.example/channels")).isNull();
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/\\evil.example/channels")).isNull();
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/channels\r\nSet-Cookie: a=b")).isNull();
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("http://[malformed uri")).isNull();
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/api/me")).isNull();
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/ws")).isNull();
        assertThat(SameOriginPriorToLoginPersistence.sameOriginTarget("/mcp")).isNull();
    }

    @Test
    void csrfTokenFormatRejectsHtmlBreakoutCharacters() {
        assertThat(CsrfProtectionFilter.isValidTokenFormat("DC89YALnyF1rE59-0d34AUsdCgO9bPbm")).isTrue();
        assertThat(CsrfProtectionFilter.isValidTokenFormat("x\"><script>alert(1)</script>")).isFalse();
        assertThat(CsrfProtectionFilter.isValidTokenFormat("short")).isFalse();
        assertThat(CsrfProtectionFilter.isValidTokenFormat("")).isFalse();
    }
}
