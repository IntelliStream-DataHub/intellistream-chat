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

package ai.intellistream.chat.integration;

import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.mcp.McpToolDispatcher;
import ai.intellistream.chat.moderation.AccountSuspendedException;
import ai.intellistream.chat.moderation.BanService;
import ai.intellistream.chat.repository.ApiKeyRepository;
import ai.intellistream.chat.repository.UserRepository;
import ai.intellistream.chat.security.ApiKeyAuthenticationToken;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.PublicBadRequestException;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.ApiKeyService;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.ChannelAlertPublisher;
import ai.intellistream.chat.web.ConversationAlertPublisher;
import ai.intellistream.chat.web.LinkPreviews;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * End-to-end Postgres 18 integration tests for V19 personal API keys and MCP agent tool calls.
 *
 * <p>Deliberately NOT class-level {@code @Transactional}: each call runs in its own real
 * transaction under {@code spring.jpa.open-in-view=false}, catching any detached
 * {@code LazyInitializationException} on the MCP / API-key hot paths.
 */
@Testcontainers
@SpringBootTest(
        classes = IntegrationTestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
class ApiKeyAndMcpIT {

    @Container
    @SuppressWarnings("resource")
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:18-alpine")
            .withDatabaseName("chat")
            .withUsername("chat")
            .withPassword("chat");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        TestLuceneDirs.register(registry);
    }

    @Autowired UserRepository users;
    @Autowired ApiKeyRepository apiKeys;
    @Autowired ApiKeyService apiKeyService;
    @Autowired ChannelService channelService;
    @Autowired MessageService messageService;
    @Autowired ConversationService conversationService;
    @Autowired SearchService searchService;
    @Autowired UserService userService;
    @Autowired ReactionService reactionService;
    @Autowired AttachmentService attachmentService;
    @Autowired PollService pollService;
    @Autowired MarkdownRenderer markdown;
    @Autowired BanService banService;
    @Autowired TransactionTemplate tx;
    @PersistenceContext EntityManager em;

    private static final AtomicInteger SEQ = new AtomicInteger();

    private User newUser(String prefix) {
        var n = prefix + "-" + SEQ.incrementAndGet();
        return users.save(new User("kc-" + n, n, n + "@example.com", n));
    }

    @Test
    void apiKeyCreateAuthenticateExpireRevokeAndSuspendEndToEnd() {
        var alice = newUser("alice");
        var bob = newUser("bob");
        var admin = newUser("admin");
        admin.setAdmin(true);
        admin = users.save(admin);

        var created = apiKeyService.create(alice, "Claude Code", 7);
        assertThat(created.plaintextToken()).startsWith("ichat_");

        // Authenticate works immediately (detached, open-in-view=false) and stamps last_used_at.
        var auth = apiKeyService.authenticate(created.plaintextToken());
        assertThat(auth).isPresent();
        assertThat(auth.get().user().getId()).isEqualTo(alice.getId());
        assertThat(apiKeys.findById(created.apiKey().getId()).orElseThrow().getLastUsedAt()).isNotNull();

        // CurrentUser resolves ApiKeyAuthenticationToken cleanly.
        var currentUser = new CurrentUser(userService, users);
        var springToken = new ApiKeyAuthenticationToken(
                alice.getId(), alice.getSubject(), alice.getUsername(), created.apiKey().getId());
        assertThat(currentUser.resolve(springToken).getId()).isEqualTo(alice.getId());

        // Another user cannot revoke Alice's key.
        assertThatThrownBy(() -> apiKeyService.revoke(bob, created.apiKey().getId()))
                .isInstanceOf(ResourceNotFoundException.class);

        // Revoking immediately invalidates the key.
        apiKeyService.revoke(alice, created.apiKey().getId());
        assertThat(apiKeyService.authenticate(created.plaintextToken())).isEmpty();

        // Expired key is rejected.
        var shortKey = apiKeyService.create(alice, "Expiring", 1);
        tx.executeWithoutResult(s -> em.createNativeQuery("update api_keys set expires_at = :past where id = :id")
                .setParameter("past", Timestamp.from(Instant.now().minus(Duration.ofMinutes(1))))
                .setParameter("id", shortKey.apiKey().getId())
                .executeUpdate());
        assertThat(apiKeyService.authenticate(shortKey.plaintextToken())).isEmpty();

        // BanService.suspend permanently revokes active API keys in Postgres AND blocks CurrentUser;
        // even if the account is later unsuspended, previously revoked keys stay permanently revoked.
        var activeKey = apiKeyService.create(alice, "Before ban", 30);
        banService.suspend(admin, alice, "test ban");
        assertThat(apiKeyService.authenticate(activeKey.plaintextToken())).isEmpty();
        assertThat(apiKeys.findById(activeKey.apiKey().getId()).orElseThrow().getRevokedAt()).isNotNull();
        var activeToken = new ApiKeyAuthenticationToken(
                alice.getId(), alice.getSubject(), alice.getUsername(), activeKey.apiKey().getId());
        assertThatThrownBy(() -> currentUser.resolve(activeToken))
                .isInstanceOf(AccountSuspendedException.class);

        banService.unsuspend(admin, alice);
        assertThat(apiKeyService.authenticate(activeKey.plaintextToken())).isEmpty();
    }

    @Test
    void mcpToolsSendChannelAndDirectMessagesIncludingSelfNotify() throws Exception {
        var alice = newUser("alice");
        var bob = newUser("bob");
        var ch = channelService.create("deploys-" + SEQ.incrementAndGet(), "Deploy alerts", ChannelType.PUBLIC, alice);
        channelService.join(ch, bob);

        var mapper = new ObjectMapper();
        var convAlerts = mock(ConversationAlertPublisher.class);
        var linkPreviews = mock(LinkPreviews.class);
        org.mockito.Mockito.when(linkPreviews.decorate(any(ai.intellistream.chat.web.dto.MessageDto.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        var dispatcher = new McpToolDispatcher(
                channelService, messageService, conversationService, searchService, userService,
                reactionService, attachmentService, pollService, markdown,
                mock(SimpMessagingTemplate.class),
                mock(ChannelAlertPublisher.class),
                convAlerts,
                linkPreviews,
                new RateLimiter());

        // Read-only get_conversation_messages must NOT create a new DM when none exists yet.
        assertThatThrownBy(() -> dispatcher.call(alice, "get_conversation_messages",
                mapper.readTree("{\"username\":\"" + bob.getUsername() + "\"}")))
                .isInstanceOf(ResourceNotFoundException.class);

        // Send a channel message mentioning Bob.
        var chSent = dispatcher.call(alice, "send_channel_message",
                mapper.readTree("{\"channel_name\":\"" + ch.getName() + "\",\"body\":\"Deploy complete @" + bob.getUsername() + "\"}"));
        assertThat(chSent.get("isError")).isEqualTo(false);
        var chMessages = dispatcher.call(bob, "get_channel_messages",
                mapper.readTree("{\"channel_id\":" + ch.getId() + ",\"limit\":10}"));
        assertThat(chMessages.get("content").toString()).contains("Deploy complete");

        // Send a self-DM (agent notifying the key owner that a task finished) + DM to Bob.
        var selfDm = dispatcher.call(alice, "send_direct_message",
                mapper.readTree("{\"username\":\"" + alice.getUsername() + "\",\"body\":\"Task #42 finished!\"}"));
        assertThat(selfDm.get("isError")).isEqualTo(false);
        verify(convAlerts).alertSelf(any(), any());

        var toBob = dispatcher.call(alice, "send_direct_message",
                mapper.readTree("{\"username\":\"" + bob.getUsername() + "\",\"body\":\"Hey Bob, build is ready.\"}"));
        assertThat(toBob.get("isError")).isEqualTo(false);

        var dmRead = dispatcher.call(bob, "get_conversation_messages",
                mapper.readTree("{\"username\":\"" + alice.getUsername() + "\",\"limit\":10}"));
        assertThat(dmRead.get("content").toString()).contains("Hey Bob, build is ready.");

        var convList = dispatcher.call(alice, "list_conversations", mapper.readTree("{}"));
        assertThat(convList.get("content").toString()).contains("\"selfConversation\":true");

        // Detached open-in-view=false coverage for channel thread reply, DM thread reply, add_reaction, search_messages.
        @SuppressWarnings("unchecked")
        var chSentText = ((java.util.List<java.util.Map<String, Object>>) chSent.get("content")).getFirst().get("text").toString();
        long chMsgId = mapper.readTree(chSentText).get("id").asLong();

        var chReply = dispatcher.call(bob, "send_channel_message",
                mapper.readTree("{\"parent_message_id\":" + chMsgId + ",\"body\":\"Thanks for the deploy!\"}"));
        assertThat(chReply.get("isError")).isEqualTo(false);

        var reacted = dispatcher.call(bob, "add_reaction",
                mapper.readTree("{\"message_id\":" + chMsgId + ",\"emoji\":\"🚀\"}"));
        assertThat(reacted.get("isError")).isEqualTo(false);

        @SuppressWarnings("unchecked")
        var dmSentText = ((java.util.List<java.util.Map<String, Object>>) toBob.get("content")).getFirst().get("text").toString();
        long dmMsgId = mapper.readTree(dmSentText).get("id").asLong();
        var dmReply = dispatcher.call(bob, "send_direct_message",
                mapper.readTree("{\"parent_message_id\":" + dmMsgId + ",\"body\":\"On it!\"}"));
        assertThat(dmReply.get("isError")).isEqualTo(false);

        var search = dispatcher.call(bob, "search_messages",
                mapper.readTree("{\"query\":\"Deploy complete\",\"limit\":10}"));
        assertThat(search.get("isError")).isEqualTo(false);
        assertThat(search.get("content").toString()).contains("Deploy complete");
    }

    @Test
    void concurrentApiKeyCreatesNeverExceedPerUserCap() throws Exception {
        var owner = newUser("race-owner");
        // Default cap is 10; pre-fill 8 slots so 8 racing threads contend for the last 2 slots.
        for (int i = 0; i < 8; i++) {
            apiKeyService.create(owner, "Seed-" + i, 7);
        }

        int threads = 8;
        var barrier = new CyclicBarrier(threads);
        var pool = Executors.newFixedThreadPool(threads);
        var succeeded = new AtomicInteger();
        var rejected = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    barrier.await();
                    try {
                        apiKeyService.create(owner, "Race-" + idx, 7);
                        succeeded.incrementAndGet();
                    } catch (PublicBadRequestException ex) {
                        assertThat(ex.getMessage()).contains("at most 10");
                        rejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (var f : futures) {
                try {
                    f.get();
                } catch (ExecutionException e) {
                    throw new AssertionError("Unexpected failure in concurrent API key create", e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(succeeded.get()).isEqualTo(2);
        assertThat(rejected.get()).isEqualTo(6);
        assertThat(apiKeys.countActiveByUserId(owner.getId(), Instant.now())).isEqualTo(10L);
    }
}
