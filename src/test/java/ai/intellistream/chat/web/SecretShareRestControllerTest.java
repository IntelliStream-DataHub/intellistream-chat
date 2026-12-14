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

package ai.intellistream.chat.web;

import ai.intellistream.chat.secretshare.SecretShareService;
import ai.intellistream.chat.secretshare.SecretShareService.Outcome;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimitExceededException;
import ai.intellistream.chat.security.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The status and open routes take requests from anyone, so their body is read by hand under a hard
 * cap instead of being handed to the JSON converter, which would read all of it first.
 */
class SecretShareRestControllerTest {

    private static MockHttpServletRequest body(String json) {
        var request = new MockHttpServletRequest("POST", "/api/secrets/x/open");
        request.setContentType("application/json");
        request.setContent(json.getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private static MockHttpServletRequest anonymousStatusRequest(String remoteAddr) {
        var request = new MockHttpServletRequest("POST", "/api/secrets/pub-1/status");
        request.setContentType("application/json");
        request.setRemoteAddr(remoteAddr);
        request.setContent(("{\"verifier\":\"" + "A".repeat(43) + "\"}").getBytes(StandardCharsets.UTF_8));
        return request;
    }

    private static SecretShareRestController newController(RateLimiter rateLimiter) {
        var secrets = mock(SecretShareService.class);
        when(secrets.status(any(), any(), anyBoolean(), any())).thenReturn(new Outcome.NotFound<>());
        var currentUser = mock(CurrentUser.class);
        when(currentUser.signedIn(any())).thenReturn(Optional.empty());
        return new SecretShareRestController(secrets, currentUser, rateLimiter);
    }

    @Test
    void theExactShapeIsAccepted() {
        var key = "Ab-_".repeat(10) + "xyz";
        assertThat(SecretShareRestController.readVerifier(body("{\"verifier\":\"" + key + "\"}"))).isEqualTo(key);
        assertThat(SecretShareRestController.readVerifier(body(" { \"verifier\" : \"" + key + "\" } \n"))).isEqualTo(key);
    }

    @Test
    void anythingLargerThanTheCapIsRefusedWithoutReadingItAll() {
        var huge = "{\"verifier\":\"" + "A".repeat(43) + "\",\"pad\":\"" + "x".repeat(5_000_000) + "\"}";
        assertThat(SecretShareRestController.readVerifier(body(huge))).isNull();
    }

    @Test
    void anyOtherShapeIsRefused() {
        var key = "A".repeat(43);
        assertThat(SecretShareRestController.readVerifier(body(""))).isNull();
        assertThat(SecretShareRestController.readVerifier(body("{}"))).isNull();
        assertThat(SecretShareRestController.readVerifier(body("{\"verifier\":\"" + key + "\",\"x\":1}"))).isNull();
        assertThat(SecretShareRestController.readVerifier(body("{\"verifier\":\"" + key + "A\"}"))).isNull();
        assertThat(SecretShareRestController.readVerifier(body("{\"verifier\":\"" + key.substring(1) + "+\"}"))).isNull();
        assertThat(SecretShareRestController.readVerifier(body("verifier=" + key))).isNull();
    }

    @Test
    void oneAddressHammeringCannotExhaustSharedAnonymousBudget() {
        var controller = newController(new RateLimiter());

        // Single address spends its own 30/min allowance.
        for (int i = 0; i < 30; i++) {
            assertThat(controller.status("pub-1", anonymousStatusRequest("203.0.113.10"), null).getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }
        // Further floods from the same address are refused without draining the 300/min shared bucket.
        for (int i = 0; i < 320; i++) {
            assertThatThrownBy(() -> controller.status("pub-1", anonymousStatusRequest("203.0.113.10"), null))
                    .isInstanceOf(RateLimitExceededException.class);
        }
        // Another signed-out visitor still succeeds.
        assertThat(controller.status("pub-1", anonymousStatusRequest("198.51.100.7"), null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void varyingAddressesStillHitSharedAnonymousCeiling() {
        var controller = newController(new RateLimiter());

        for (int i = 0; i < 300; i++) {
            var ip = "198.51." + (i / 250) + "." + ((i % 250) + 1);
            assertThat(controller.status("pub-1", anonymousStatusRequest(ip), null).getStatusCode())
                    .isEqualTo(HttpStatus.NOT_FOUND);
        }
        assertThatThrownBy(() -> controller.status("pub-1", anonymousStatusRequest("203.0.113.99"), null))
                .isInstanceOf(RateLimitExceededException.class);
    }
}
