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

package ai.intellistream.chat.service;

import ai.intellistream.chat.domain.ApiKey;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.repository.ApiKeyRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiKeyServiceTest {

    private ApiKeyRepository keyRepo;
    private UserRepository userRepo;
    private ApiKeyService service;
    private User alice;

    @BeforeEach
    void setUp() {
        keyRepo = mock(ApiKeyRepository.class);
        userRepo = mock(UserRepository.class);
        service = new ApiKeyService(keyRepo, userRepo, true, 3);
        alice = new User("kc-alice", "alice", "alice@example.com", "Alice");
        ReflectionTestUtils.setField(alice, "id", 10L);
        when(userRepo.findByIdForUpdate(10L)).thenReturn(Optional.of(alice));
        when(keyRepo.save(any(ApiKey.class))).thenAnswer(inv -> {
            ApiKey k = inv.getArgument(0);
            ReflectionTestUtils.setField(k, "id", 99L);
            return k;
        });
    }

    @Test
    void createsKeysOnlyFor1_7_30DaysWithSha256Hash() {
        for (int days : new int[]{1, 7, 30}) {
            var created = service.create(alice, "Agent " + days + "d", days);
            assertThat(created.plaintextToken()).startsWith(ApiKeyService.TOKEN_PREFIX);
            assertThat(ApiKeyService.looksLikeApiKey(created.plaintextToken())).isTrue();
            assertThat(created.apiKey().getKeyHash())
                    .isEqualTo(ApiKeyService.sha256Hex(created.plaintextToken()))
                    .isNotEqualTo(created.plaintextToken())
                    .hasSize(64);
            assertThat(created.apiKey().getKeyPrefix()).isEqualTo(created.plaintextToken().substring(0, 12));
            assertThat(Duration.between(created.apiKey().getCreatedAt(), created.apiKey().getExpiresAt()))
                    .isEqualTo(Duration.ofDays(days));
        }

        for (int bad : new int[]{0, -1, 2, 14, 31, 90, 365}) {
            assertThatThrownBy(() -> service.create(alice, "Bad", bad))
                    .isInstanceOf(PublicBadRequestException.class)
                    .hasMessageContaining("1, 7, or 30");
        }
    }

    @Test
    void enforcesMaxActiveKeysAndRejectsBlankName() {
        when(keyRepo.countActiveByUserId(eq(10L), any())).thenReturn(3L);
        assertThatThrownBy(() -> service.create(alice, "Fourth", 7))
                .isInstanceOf(PublicBadRequestException.class)
                .hasMessageContaining("at most 3");
        verify(userRepo).findByIdForUpdate(10L);

        assertThatThrownBy(() -> service.create(alice, "   ", 7))
                .isInstanceOf(PublicBadRequestException.class)
                .hasMessageContaining("name is required");
    }

    @Test
    void authenticatesActiveKeyAndRejectsExpiredRevokedOrSuspended() {
        var token = "ichat_abcdefghijklmnopqrstuvwxyz0123456789ABCDE";
        var hash = ApiKeyService.sha256Hex(token);
        var now = Instant.now();
        var active = new ApiKey(alice, "CI", "ichat_abcdef", hash, now.minusSeconds(60), now.plusSeconds(3600));
        ReflectionTestUtils.setField(active, "id", 5L);

        when(keyRepo.findByKeyHashWithUser(hash)).thenReturn(Optional.of(active));
        var ok = service.authenticate(token);
        assertThat(ok).isPresent();
        assertThat(ok.get().user()).isSameAs(alice);
        verify(keyRepo).touchLastUsed(eq(5L), any(), any());

        // Revoked key is rejected immediately.
        active.revoke(now);
        assertThat(service.authenticate(token)).isEmpty();

        // Expired key is rejected.
        var expired = new ApiKey(alice, "Old", "ichat_abcdef", hash,
                now.minus(Duration.ofDays(8)), now.minusSeconds(1));
        when(keyRepo.findByKeyHashWithUser(hash)).thenReturn(Optional.of(expired));
        assertThat(service.authenticate(token)).isEmpty();

        // Suspended owner returns VerifyResult.Suspended (and empty from authenticate) without touching last_used_at.
        var fresh = new ApiKey(alice, "Fresh", "ichat_abcdef", hash, now.minusSeconds(10), now.plusSeconds(3600));
        ReflectionTestUtils.setField(fresh, "id", 6L);
        alice.suspend(alice, "banned");
        when(keyRepo.findByKeyHashWithUser(hash)).thenReturn(Optional.of(fresh));
        assertThat(service.verify(token)).isInstanceOf(ApiKeyService.VerifyResult.Suspended.class);
        assertThat(service.authenticate(token)).isEmpty();
        verify(keyRepo, never()).touchLastUsed(eq(6L), any(), any());
    }

    @Test
    void revokeEnforcesOwnership() {
        when(keyRepo.findByIdAndUserId(77L, 10L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.revoke(alice, 77L))
                .isInstanceOf(ResourceNotFoundException.class);
        verify(keyRepo, never()).save(any());
    }

    @Test
    void looksLikeApiKeyRejectsJwtsAndInvalidChars() {
        assertThat(ApiKeyService.looksLikeApiKey("eyJhbGciOiJSUzI1NiJ9.payload.sig")).isFalse();
        assertThat(ApiKeyService.looksLikeApiKey("ichat_short")).isFalse();
        assertThat(ApiKeyService.looksLikeApiKey("ichat_bad char in token 1234567890")).isFalse();
        assertThat(ApiKeyService.looksLikeApiKey(null)).isFalse();
    }
}
