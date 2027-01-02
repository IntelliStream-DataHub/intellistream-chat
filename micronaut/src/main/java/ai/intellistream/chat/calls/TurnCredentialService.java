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

package ai.intellistream.chat.calls;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;

/** Mints short-lived coturn REST-API HMAC-SHA1 credentials. */
@Singleton
public class TurnCredentialService {

    private static final String HMAC_SHA1 = "HmacSHA1";

    private final CallProperties properties;
    private final Clock clock;

    @Inject
    public TurnCredentialService(CallProperties properties) {
        this(properties, Clock.systemUTC());
    }

    public TurnCredentialService(CallProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public TurnCredential mint(String identity) {
        Instant expiry = clock.instant().plus(properties.getCredentialTtl());
        String username = expiry.getEpochSecond() + ":" + identity;
        return new TurnCredential(username, sign(username), expiry);
    }

    private String sign(String username) {
        try {
            var mac = Mac.getInstance(HMAC_SHA1);
            mac.init(new SecretKeySpec(
                    properties.getTurnSecret().getBytes(StandardCharsets.UTF_8), HMAC_SHA1));
            return Base64.getEncoder()
                    .encodeToString(mac.doFinal(username.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("Cannot mint TURN credential", e);
        }
    }

    public record TurnCredential(String username, String credential, Instant expiresAt) {}
}
