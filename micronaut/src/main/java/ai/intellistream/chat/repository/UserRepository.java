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

package ai.intellistream.chat.repository;

import ai.intellistream.chat.domain.DateStyle;
import ai.intellistream.chat.domain.HourCycle;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.User;
import io.micronaut.data.annotation.Query;
import io.micronaut.data.jdbc.annotation.JdbcRepository;
import io.micronaut.data.model.query.builder.sql.Dialect;
import io.micronaut.data.repository.CrudRepository;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@JdbcRepository(dialect = Dialect.POSTGRES)
public interface UserRepository extends CrudRepository<User, Long> {

    Optional<User> findByIdAndTenantId(Long id, Long tenantId);

    Optional<User> findByTenantIdAndSubject(Long tenantId, String subject);

    @Query("SELECT * FROM users WHERE subject = :subject ORDER BY id ASC")
    List<User> findAllBySubject(String subject);

    Optional<User> findByTenantIdAndUsername(Long tenantId, String username);

    Optional<User> findByTenantIdAndUsernameIgnoreCase(Long tenantId, String username);

    List<User> findByTenantIdAndEmailIgnoreCase(Long tenantId, String email);

    List<User> findByTenantIdOrderByCreatedAtAsc(Long tenantId);

    List<User> findByIdIn(Collection<Long> ids);

    List<User> findByTenantIdAndIdIn(Long tenantId, Collection<Long> ids);

    List<User> findByTenantIdAndUsernameIn(Long tenantId, Collection<String> usernames);

    @Query("SELECT id FROM users WHERE tenant_id = :tenantId AND suspended_at IS NOT NULL")
    List<Long> findSuspendedIds(Long tenantId);

    @Query("SELECT * FROM users WHERE id = :id FOR UPDATE")
    Optional<User> findByIdForUpdate(Long id);

    @Query("SELECT * FROM users WHERE id = :id AND tenant_id = :tenantId FOR UPDATE")
    Optional<User> findByIdAndTenantIdForUpdate(Long id, Long tenantId);

    @Query("INSERT INTO users (tenant_id, subject, username, email, email_verified, display_name, admin, created_at) "
            + "VALUES (:tenantId, :subject, :username, :email, :emailVerified, :displayName, :admin, :createdAt) "
            + "ON CONFLICT DO NOTHING")
    void insertIgnore(Long tenantId, String subject, String username, @Nullable String email,
                      boolean emailVerified, @Nullable String displayName, boolean admin, Instant createdAt);

    @Query("UPDATE users SET subject = :subject, username = :username, email = :email, "
            + "email_verified = :emailVerified, display_name = :displayName, admin = :admin "
            + "WHERE id = :id")
    void updateIdentity(Long id, String subject, String username, @Nullable String email,
                        boolean emailVerified, @Nullable String displayName, boolean admin);

    @Query("UPDATE users SET last_active_at = :at WHERE id = :id")
    void touchLastActive(Long id, Instant at);

    @Query("UPDATE users SET avatar_storage_key = :storageKey, avatar_content_type = :contentType, "
            + "avatar_updated_at = :updatedAt WHERE id = :id")
    long updateAvatar(Long id, @Nullable String storageKey, @Nullable String contentType,
                      @Nullable Instant updatedAt);

    @Query("UPDATE users SET oidc_zone_id = :oidcZoneId WHERE id = :id")
    long updateOidcZone(Long id, @Nullable String oidcZoneId);

    @Query("UPDATE users SET theme = :theme WHERE id = :id")
    long updateTheme(Long id, String theme);

    @Query("UPDATE users SET zone_id = :zoneId WHERE id = :id")
    long updateZoneId(Long id, @Nullable String zoneId);

    @Query("UPDATE users SET zone_id = :zoneId, zone_prompt_dismissed = true WHERE id = :id")
    long updateZoneIdAndDismissPrompt(Long id, String zoneId);

    @Query("UPDATE users SET detected_zone_id = :detectedZoneId, zone_prompt_dismissed = true WHERE id = :id")
    long updateDetectedZone(Long id, String detectedZoneId);

    @Query("UPDATE users SET hour_cycle = :hourCycle, date_style = :dateStyle WHERE id = :id")
    long updateTimeFormat(Long id, HourCycle hourCycle, DateStyle dateStyle);

    @Query("UPDATE users SET zone_prompt_dismissed = true WHERE id = :id")
    long dismissZonePrompt(Long id);

    @Query("UPDATE users SET tutorial_dismissed = true WHERE id = :id")
    long dismissTutorial(Long id);

    @Query("SELECT avatar_storage_key FROM users WHERE avatar_storage_key IS NOT NULL")
    List<String> findAllAvatarStorageKeys();

    @Query("SELECT * FROM users WHERE tenant_id = :tenantId AND lower(username) IN (:lowerUsernames)")
    List<User> findByTenantIdAndLowerUsernameIn(Long tenantId, Collection<String> lowerUsernames);

    @Query("UPDATE users SET suspended_at = :suspendedAt, suspension_note = :note, suspended_by = :suspendedBy "
            + "WHERE id = :id")
    void updateSuspension(Long id, @Nullable Instant suspendedAt, @Nullable String note, @Nullable Long suspendedBy);

    @Query("UPDATE users SET notify_default = :level WHERE id = :id")
    long updateNotifyDefault(Long id, NotificationLevel level);

    @Query("UPDATE users SET notify_dm_default = :level WHERE id = :id")
    long updateNotifyDmDefault(Long id, NotificationLevel level);

    @Query("UPDATE users SET email_notify_enabled = :enabled, "
            + "email_notify_delay_minutes = :delayMinutes, email_notify_repeat_minutes = :repeatMinutes "
            + "WHERE id = :id")
    long updateEmailNotifyDefault(Long id, boolean enabled,
                                  @Nullable Integer delayMinutes, @Nullable Integer repeatMinutes);

    @Query("SELECT u.* FROM users u "
            + "WHERE u.tenant_id = :tenantId "
            + "AND u.suspended_at IS NULL "
            + "AND (CAST(:usernamePattern AS text) IS NULL OR lower(u.username) LIKE :usernamePattern ESCAPE '\\' "
            + "     OR lower(COALESCE(u.display_name, '')) LIKE :usernamePattern ESCAPE '\\') "
            + "AND (CAST(:domainPattern AS text) IS NULL OR lower(COALESCE(u.email, '')) LIKE :domainPattern ESCAPE '\\') "
            + "AND NOT EXISTS (SELECT 1 FROM channel_members cm WHERE cm.channel_id = :channelId AND cm.user_id = u.id) "
            + "ORDER BY u.created_at DESC, u.id DESC "
            + "LIMIT :limit")
    List<User> searchInviteCandidatesRecent(Long tenantId, Long channelId, @Nullable String usernamePattern,
                                            @Nullable String domainPattern, int limit);

    @Query("SELECT u.* FROM users u "
            + "WHERE u.tenant_id = :tenantId "
            + "AND u.suspended_at IS NULL "
            + "AND (CAST(:usernamePattern AS text) IS NULL OR lower(u.username) LIKE :usernamePattern ESCAPE '\\' "
            + "     OR lower(COALESCE(u.display_name, '')) LIKE :usernamePattern ESCAPE '\\') "
            + "AND (CAST(:domainPattern AS text) IS NULL OR lower(COALESCE(u.email, '')) LIKE :domainPattern ESCAPE '\\') "
            + "AND NOT EXISTS (SELECT 1 FROM channel_members cm WHERE cm.channel_id = :channelId AND cm.user_id = u.id) "
            + "ORDER BY lower(u.username) ASC, u.id ASC "
            + "LIMIT :limit")
    List<User> searchInviteCandidatesAlpha(Long tenantId, Long channelId, @Nullable String usernamePattern,
                                           @Nullable String domainPattern, int limit);

    @Query("SELECT u.* FROM users u "
            + "WHERE u.tenant_id = :tenantId "
            + "AND u.suspended_at IS NULL "
            + "AND (CAST(:usernamePattern AS text) IS NULL OR lower(u.username) LIKE :usernamePattern ESCAPE '\\' "
            + "     OR lower(COALESCE(u.display_name, '')) LIKE :usernamePattern ESCAPE '\\') "
            + "AND (CAST(:domainPattern AS text) IS NULL OR lower(COALESCE(u.email, '')) LIKE :domainPattern ESCAPE '\\') "
            + "ORDER BY u.created_at DESC, u.id DESC "
            + "LIMIT :limit")
    List<User> searchDirectoryRecent(Long tenantId, @Nullable String usernamePattern,
                                     @Nullable String domainPattern, int limit);

    @Query("SELECT u.* FROM users u "
            + "WHERE u.tenant_id = :tenantId "
            + "AND u.suspended_at IS NULL "
            + "AND (CAST(:usernamePattern AS text) IS NULL OR lower(u.username) LIKE :usernamePattern ESCAPE '\\' "
            + "     OR lower(COALESCE(u.display_name, '')) LIKE :usernamePattern ESCAPE '\\') "
            + "AND (CAST(:domainPattern AS text) IS NULL OR lower(COALESCE(u.email, '')) LIKE :domainPattern ESCAPE '\\') "
            + "ORDER BY lower(u.username) ASC, u.id ASC "
            + "LIMIT :limit")
    List<User> searchDirectoryAlpha(Long tenantId, @Nullable String usernamePattern,
                                    @Nullable String domainPattern, int limit);

    @Query("SELECT u.* FROM users u "
            + "JOIN channel_members cm ON cm.user_id = u.id "
            + "WHERE u.tenant_id = :tenantId AND cm.channel_id = :channelId AND u.suspended_at IS NULL "
            + "AND (CAST(:pattern AS text) IS NULL OR lower(u.username) LIKE :pattern ESCAPE '\\' "
            + "     OR lower(COALESCE(u.display_name, '')) LIKE :pattern ESCAPE '\\') "
            + "ORDER BY lower(u.username) ASC, u.id ASC LIMIT :limit")
    List<User> searchChannelMembersForMention(Long tenantId, Long channelId, @Nullable String pattern, int limit);

    @Query("SELECT u.* FROM users u "
            + "WHERE u.tenant_id = :tenantId AND u.suspended_at IS NULL "
            + "AND NOT EXISTS (SELECT 1 FROM channel_members cm WHERE cm.channel_id = :channelId AND cm.user_id = u.id) "
            + "AND (CAST(:pattern AS text) IS NULL OR lower(u.username) LIKE :pattern ESCAPE '\\' "
            + "     OR lower(COALESCE(u.display_name, '')) LIKE :pattern ESCAPE '\\') "
            + "ORDER BY lower(u.username) ASC, u.id ASC LIMIT :limit")
    List<User> searchNonChannelMembersForMention(Long tenantId, Long channelId, @Nullable String pattern, int limit);

    @Query("SELECT u.* FROM users u "
            + "JOIN conversation_members cm ON cm.user_id = u.id "
            + "WHERE u.tenant_id = :tenantId AND cm.conversation_id = :conversationId AND u.suspended_at IS NULL "
            + "AND (CAST(:pattern AS text) IS NULL OR lower(u.username) LIKE :pattern ESCAPE '\\' "
            + "     OR lower(COALESCE(u.display_name, '')) LIKE :pattern ESCAPE '\\') "
            + "ORDER BY lower(u.username) ASC, u.id ASC LIMIT :limit")
    List<User> searchConversationMembersForMention(Long tenantId, Long conversationId,
                                                   @Nullable String pattern, int limit);
}
