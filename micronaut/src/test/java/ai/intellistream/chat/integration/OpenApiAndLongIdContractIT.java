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

import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.web.dto.ApiKeyDto;
import ai.intellistream.chat.web.dto.AttachmentDto;
import ai.intellistream.chat.web.dto.CallEvent;
import ai.intellistream.chat.web.dto.ChannelBrowseDto;
import ai.intellistream.chat.web.dto.ChannelDto;
import ai.intellistream.chat.web.dto.ChannelEvent;
import ai.intellistream.chat.web.dto.ChannelFileDto;
import ai.intellistream.chat.web.dto.ChannelSidebarDto;
import ai.intellistream.chat.web.dto.ConversationAttachmentDto;
import ai.intellistream.chat.web.dto.ConversationDto;
import ai.intellistream.chat.web.dto.ConversationEvent;
import ai.intellistream.chat.web.dto.ConversationMessageDto;
import ai.intellistream.chat.web.dto.CreatedApiKeyDto;
import ai.intellistream.chat.web.dto.MentionInboxItemDto;
import ai.intellistream.chat.web.dto.MessageDto;
import ai.intellistream.chat.web.dto.MessageEvent;
import ai.intellistream.chat.web.dto.PollDto;
import ai.intellistream.chat.web.dto.SavedMessageDto;
import ai.intellistream.chat.web.dto.SearchHitDto;
import ai.intellistream.chat.web.dto.UserFileDto;
import io.micronaut.context.ApplicationContext;
import io.micronaut.context.env.yaml.YamlPropertySourceLoader;
import io.micronaut.http.HttpRequest;
import io.micronaut.http.client.HttpClient;
import io.micronaut.json.JsonMapper;
import io.micronaut.runtime.server.EmbeddedServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contract tests pinning:
 * <ol>
 *   <li>{@code GET /openapi.yaml} serves a valid OpenAPI 3.1 document covering all core endpoints.</li>
 *   <li>Every REST/WS response DTO carrying boxed {@code Long} identifiers serializes values
 *       above JavaScript's 53-bit {@code Number.MAX_SAFE_INTEGER} ({@code 9007199254740993}) as
 *       exact quoted JSON strings (never truncated JSON numbers) under the live Micronaut
 *       {@link JsonMapper}.</li>
 * </ol>
 */
@Testcontainers
class OpenApiAndLongIdContractIT {

    /** 2^53 + 1: loses precision in JavaScript if emitted as an unquoted JSON number. */
    private static final long UNSAFE_JS_ID = 9_007_199_254_740_993L;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine")
            .withDatabaseName("ichat_contract")
            .withUsername("ichat")
            .withPassword("ichat");

    @Test
    @SuppressWarnings("unchecked")
    void openApiSpecIsValidYamlAndAllResponseDtosSerializeBoxedLongIdsAsStrings(@TempDir Path tempDir)
            throws Exception {
        try (EmbeddedServer server = ApplicationContext.run(EmbeddedServer.class, Map.ofEntries(
                Map.entry("micronaut.server.port", -1),
                Map.entry("datasources.default.url", POSTGRES.getJdbcUrl()),
                Map.entry("datasources.default.username", POSTGRES.getUsername()),
                Map.entry("datasources.default.password", POSTGRES.getPassword()),
                Map.entry("ichat.security.keycloak.issuer-uri", "http://localhost:8081/realms/ichat-realm"),
                Map.entry("micronaut.security.oauth2.enabled", false),
                Map.entry("ichat.search.lucene-dir", tempDir.resolve("lucene").toString()),
                Map.entry("ichat.attachments.dir", tempDir.resolve("att").toString()),
                Map.entry("ichat.avatars.dir", tempDir.resolve("av").toString()),
                Map.entry("ichat.branding.dir", tempDir.resolve("br").toString()),
                Map.entry("ichat.link-previews.enabled", false),
                Map.entry("ichat.cleanup.enabled", false),
                Map.entry("ichat.moderation.purge-enabled", false),
                Map.entry("ichat.mail.scheduler-enabled", false),
                Map.entry("ichat.write-behind.enabled", false)));
             HttpClient http = HttpClient.create(server.getURL())) {

            // 1. OpenAPI 3.1 contract check (parsed cleanly through Micronaut's YAML loader,
            //    which flattens nested mappings to dotted keys such as "paths./api/channels.get...")
            String yamlText = http.toBlocking().retrieve(HttpRequest.GET("/openapi.yaml"), String.class);
            Map<String, Object> spec = new YamlPropertySourceLoader()
                    .read("openapi", new ByteArrayInputStream(yamlText.getBytes(StandardCharsets.UTF_8)));
            assertThat(spec.get("openapi")).asString().startsWith("3.1");
            for (String expectedPath : List.of(
                    "/api/channels",
                    "/api/channels/{id}/messages",
                    "/api/conversations/direct",
                    "/api/search",
                    "/api/saved",
                    "/api/secrets",
                    "/api/profile/api-keys",
                    "/mcp")) {
                String prefix = "paths." + expectedPath + ".";
                assertThat(spec.keySet())
                        .as("OpenAPI spec must document path %s", expectedPath)
                        .anyMatch(k -> k.startsWith(prefix));
            }

            // 2. Exhaustive boxed-Long ID serialization check across all response DTO records
            JsonMapper mapper = server.getApplicationContext().getBean(JsonMapper.class);
            List<Class<? extends Record>> dtoTypes = List.of(
                    ApiKeyDto.class,
                    AttachmentDto.class,
                    CallEvent.class,
                    ChannelBrowseDto.class,
                    ChannelDto.class,
                    ChannelEvent.class,
                    ChannelFileDto.class,
                    ChannelSidebarDto.class,
                    ConversationAttachmentDto.class,
                    ConversationDto.class,
                    ConversationEvent.class,
                    ConversationMessageDto.class,
                    CreatedApiKeyDto.class,
                    MentionInboxItemDto.class,
                    MessageDto.class,
                    MessageEvent.class,
                    PollDto.class,
                    PollDto.PollOptionDto.class,
                    SavedMessageDto.class,
                    SearchHitDto.class,
                    UserFileDto.class
            );

            String unquotedPattern = ":" + UNSAFE_JS_ID;
            String quotedLiteral = "\"" + UNSAFE_JS_ID + "\"";
            for (Class<? extends Record> dtoType : dtoTypes) {
                Object instance = instantiateWithUnsafeLongIds(dtoType);
                String json = mapper.writeValueAsString(instance);
                assertThat(json)
                        .as("%s must serialize boxed Long IDs as quoted JSON strings", dtoType.getSimpleName())
                        .contains(quotedLiteral)
                        .doesNotContain(unquotedPattern);
            }
        }
    }

    private static Object instantiateWithUnsafeLongIds(Class<? extends Record> recordClass) throws Exception {
        RecordComponent[] components = recordClass.getRecordComponents();
        Class<?>[] paramTypes = new Class<?>[components.length];
        Object[] args = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            Class<?> t = components[i].getType();
            paramTypes[i] = t;
            args[i] = sampleValue(t);
        }
        Constructor<?> ctor = recordClass.getDeclaredConstructor(paramTypes);
        ctor.setAccessible(true);
        return ctor.newInstance(args);
    }

    private static Object sampleValue(Class<?> t) throws Exception {
        if (t == Long.class) return UNSAFE_JS_ID;
        if (t == long.class) return 42L; // primitive counts/sizes remain numeric
        if (t == int.class || t == Integer.class) return 1;
        if (t == boolean.class || t == Boolean.class) return false;
        if (t == String.class) return "sample";
        if (t == Instant.class) return Instant.parse("2026-06-01T12:00:00Z");
        if (t == List.class) return List.of();
        if (t == ChannelType.class) return ChannelType.PUBLIC;
        if (t == ChannelRole.class) return ChannelRole.MEMBER;
        if (t == ConversationType.class) return ConversationType.DIRECT;
        if (t == NotificationLevel.class) return NotificationLevel.ALL;
        if (t == ApiKeyDto.class) return instantiateWithUnsafeLongIds(ApiKeyDto.class);
        if (t == MessageDto.class) return instantiateWithUnsafeLongIds(MessageDto.class);
        if (t == ChannelDto.class) return instantiateWithUnsafeLongIds(ChannelDto.class);
        if (t == ConversationMessageDto.class) return instantiateWithUnsafeLongIds(ConversationMessageDto.class);
        return null;
    }
}
