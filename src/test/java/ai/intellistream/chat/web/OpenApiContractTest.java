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

import ai.intellistream.chat.domain.ChannelRole;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.NotificationLevel;
import ai.intellistream.chat.domain.PresenceKind;
import ai.intellistream.chat.domain.SecretState;
import ai.intellistream.chat.linkpreview.VideoLinks;
import ai.intellistream.chat.secretshare.SecretShareService;
import ai.intellistream.chat.service.ChannelFileService;
import ai.intellistream.chat.service.UserFileService;
import ai.intellistream.chat.web.dto.*;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reflection-based parity check between the Java wire DTOs / enums and the canonical OpenAPI 3.1
 * specification ({@code openapi/openapi.yaml}). Prevents silent field renames, dropped properties,
 * or stale enum values from drifting out of sync with the Spring controllers.
 */
class OpenApiContractTest {

    private static Map<String, Object> root;
    private static Map<String, Map<String, Object>> schemas;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void loadSpec() throws IOException {
        var yaml = new Yaml();
        try (var in = new ClassPathResource("openapi/openapi.yaml").getInputStream()) {
            root = yaml.load(in);
            var components = (Map<String, Object>) root.get("components");
            schemas = (Map<String, Map<String, Object>>) components.get("schemas");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyDocumentedRecordSchemaMatchesJavaRecordComponentsExactly() {
        Map<String, Class<? extends Record>> mappedRecords = new LinkedHashMap<>();
        mappedRecords.put("ApiKeyDto", ApiKeyDto.class);
        mappedRecords.put("CreateApiKeyRequest", CreateApiKeyRequest.class);
        mappedRecords.put("CreatedApiKeyDto", CreatedApiKeyDto.class);
        mappedRecords.put("ChannelDto", ChannelDto.class);
        mappedRecords.put("ChannelBrowseDto", ChannelBrowseDto.class);
        mappedRecords.put("ChannelSidebarDto", ChannelSidebarDto.class);
        mappedRecords.put("CreateChannelRequest", CreateChannelRequest.class);
        mappedRecords.put("UpdateChannelRequest", UpdateChannelRequest.class);
        mappedRecords.put("InviteRequest", InviteRequest.class);
        mappedRecords.put("SetMemberRoleRequest", SetMemberRoleRequest.class);
        mappedRecords.put("SetFavouriteRequest", SetFavouriteRequest.class);
        mappedRecords.put("ChannelMemberDto", ChannelMemberDto.class);
        mappedRecords.put("SendMessageRequest", SendMessageRequest.class);
        mappedRecords.put("EditMessageRequest", EditMessageRequest.class);
        mappedRecords.put("ReactionRequest", ReactionRequest.class);
        mappedRecords.put("ForwardMessageRequest", ForwardMessageRequest.class);
        mappedRecords.put("AttachmentDto", AttachmentDto.class);
        mappedRecords.put("ReactionGroupDto", ReactionGroupDto.class);
        mappedRecords.put("VideoRef", VideoLinks.VideoRef.class);
        mappedRecords.put("LinkPreviewDto", LinkPreviewDto.class);
        mappedRecords.put("PollOptionDto", PollDto.PollOptionDto.class);
        mappedRecords.put("PollDto", PollDto.class);
        mappedRecords.put("CastVoteRequest", CastVoteRequest.class);
        mappedRecords.put("MessageDto", MessageDto.class);
        mappedRecords.put("ConversationDto", ConversationDto.class);
        mappedRecords.put("StartDirectRequest", StartDirectRequest.class);
        mappedRecords.put("CreateGroupRequest", CreateGroupRequest.class);
        mappedRecords.put("AddGroupMemberRequest", AddGroupMemberRequest.class);
        mappedRecords.put("ConversationMemberDto", ConversationMemberDto.class);
        mappedRecords.put("ConversationMessageDto", ConversationMessageDto.class);
        mappedRecords.put("MarkdownPreviewDto", MarkdownPreviewDto.class);
        mappedRecords.put("HtmlPreviewDto", HtmlPreviewDto.class);
        mappedRecords.put("ChannelFileDto", ChannelFileDto.class);
        mappedRecords.put("ChannelFilePage", ChannelFileService.ChannelFilePage.class);
        mappedRecords.put("UserFileDto", UserFileDto.class);
        mappedRecords.put("UserFilePage", UserFileService.FilePage.class);
        mappedRecords.put("SearchHitDto", SearchHitDto.class);
        mappedRecords.put("SavedMessageDto", SavedMessageDto.class);
        mappedRecords.put("MentionInboxItemDto", MentionInboxItemDto.class);
        mappedRecords.put("MentionCandidateDto", MentionCandidateDto.class);
        mappedRecords.put("UserProfileDto", UserProfileDto.class);
        mappedRecords.put("UserSearchResultDto", UserSearchResultDto.class);
        mappedRecords.put("PresenceDto", PresenceDto.class);
        mappedRecords.put("SetStatusRequest", SetStatusRequest.class);
        mappedRecords.put("SetPresenceKindRequest", SetPresenceKindRequest.class);
        mappedRecords.put("NotifyLevelDto", NotifyLevelDto.class);
        mappedRecords.put("SetNotifyLevelRequest", SetNotifyLevelRequest.class);
        mappedRecords.put("EmailNotifyDto", EmailNotifyDto.class);
        mappedRecords.put("SetChannelEmailNotifyRequest", SetChannelEmailNotifyRequest.class);
        mappedRecords.put("SetAccountEmailNotifyRequest", SetAccountEmailNotifyRequest.class);
        mappedRecords.put("CreateSecretRequest", CreateSecretRequest.class);
        mappedRecords.put("CreatedSecretDto", SecretShareService.Created.class);
        mappedRecords.put("SecretView", SecretShareService.SecretView.class);
        mappedRecords.put("SecretPage", SecretShareRestController.SecretPage.class);
        mappedRecords.put("IceServerDto", IceServerDto.class);
        mappedRecords.put("IceConfigDto", IceConfigDto.class);
        mappedRecords.put("AboutServerInfo", AboutDto.ServerInfo.class);
        mappedRecords.put("AboutComponent", AboutDto.Component.class);
        mappedRecords.put("AboutDto", AboutDto.class);

        for (var entry : mappedRecords.entrySet()) {
            var schemaName = entry.getKey();
            var recordClass = entry.getValue();
            var schema = schemas.get(schemaName);
            assertThat(schema)
                    .as("Schema %s exists in openapi.yaml", schemaName)
                    .isNotNull();

            var props = (Map<String, Object>) schema.get("properties");
            assertThat(props)
                    .as("Schema %s has properties", schemaName)
                    .isNotNull();

            Set<String> javaFields = Arrays.stream(recordClass.getRecordComponents())
                    .map(RecordComponent::getName)
                    .collect(Collectors.toSet());

            assertThat(props.keySet())
                    .as("OpenAPI schema %s properties match %s record components", schemaName, recordClass.getSimpleName())
                    .containsExactlyInAnyOrderElementsOf(javaFields);

            // Verify JacksonConfig wire convention: boxed Long IDs serialize as JSON strings,
            // while primitive long counts/byte sizes serialize as JSON integers.
            for (var component : recordClass.getRecordComponents()) {
                var propSpec = (Map<String, Object>) props.get(component.getName());
                Object declaredType = propSpec.get("type");
                if (component.getType() == Long.class) {
                    assertThat(typeNames(declaredType))
                            .as("Boxed Long %s.%s must be documented as OpenAPI string", schemaName, component.getName())
                            .contains("string");
                } else if (component.getType() == long.class) {
                    assertThat(typeNames(declaredType))
                            .as("Primitive long %s.%s must be documented as OpenAPI integer", schemaName, component.getName())
                            .contains("integer");
                }
            }

            // Verify @NotNull / @NotBlank request fields are marked required in the schema.
            if (schemaName.endsWith("Request")) {
                List<String> required = (List<String>) schema.getOrDefault("required", List.of());
                for (var component : recordClass.getRecordComponents()) {
                    boolean mandatory = component.isAnnotationPresent(NotNull.class)
                            || component.isAnnotationPresent(NotBlank.class);
                    if (mandatory) {
                        assertThat(required)
                                .as("Mandatory field %s.%s must be in OpenAPI required[]", schemaName, component.getName())
                                .contains(component.getName());
                    }
                }
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void conversationAttachmentMatchesAttachmentDtoShape() {
        Set<String> channelFields = Arrays.stream(AttachmentDto.class.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toSet());
        Set<String> dmFields = Arrays.stream(ConversationAttachmentDto.class.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toSet());
        assertThat(dmFields).containsExactlyInAnyOrderElementsOf(channelFields);
    }

    @Test
    @SuppressWarnings("unchecked")
    void everyDocumentedEnumSchemaMatchesJavaEnumConstants() {
        Map<String, Class<? extends Enum<?>>> mappedEnums = Map.of(
                "ChannelType", ChannelType.class,
                "ChannelRole", ChannelRole.class,
                "NotificationLevel", NotificationLevel.class,
                "ConversationType", ConversationType.class,
                "PresenceKind", PresenceKind.class,
                "SecretState", SecretState.class
        );

        for (var entry : mappedEnums.entrySet()) {
            var schemaName = entry.getKey();
            var enumClass = entry.getValue();
            var schema = schemas.get(schemaName);
            assertThat(schema).as("Enum schema %s exists", schemaName).isNotNull();
            List<String> specValues = (List<String>) schema.get("enum");
            List<String> javaValues = Arrays.stream(enumClass.getEnumConstants()).map(Enum::name).toList();
            assertThat(specValues)
                    .as("Enum %s constants match %s", schemaName, enumClass.getSimpleName())
                    .containsExactlyInAnyOrderElementsOf(javaValues);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void inlineEndpointContractsMatchControllers() {
        var paths = (Map<String, Map<String, Object>>) root.get("paths");

        // POST /api/paste/markdown response matches PasteRestController.PasteMarkdownResponse
        var pastePost = (Map<String, Object>) paths.get("/api/paste/markdown").get("post");
        var paste200 = (Map<String, Object>) ((Map<String, Object>) pastePost.get("responses")).get("200");
        var pasteJson = (Map<String, Object>) ((Map<String, Object>) paste200.get("content")).get("application/json");
        var pasteProps = (Map<String, Object>) ((Map<String, Object>) pasteJson.get("schema")).get("properties");
        Set<String> pasteJavaFields = Arrays.stream(PasteRestController.PasteMarkdownResponse.class.getRecordComponents())
                .map(RecordComponent::getName)
                .collect(Collectors.toSet());
        assertThat(pasteProps.keySet()).containsExactlyInAnyOrderElementsOf(pasteJavaFields);

        // GET /api/search `scope` parameter matches SearchScopes wire tokens
        var searchGet = (Map<String, Object>) paths.get("/api/search").get("get");
        var searchParams = (List<Map<String, Object>>) searchGet.get("parameters");
        var scopeParam = searchParams.stream()
                .filter(p -> "scope".equals(p.get("name")))
                .findFirst()
                .orElseThrow();
        var scopeEnum = (List<String>) ((Map<String, Object>) scopeParam.get("schema")).get("enum");
        assertThat(scopeEnum).containsExactlyInAnyOrder(
                SearchScopes.ACCESSIBLE,
                SearchScopes.CHANNEL,
                SearchScopes.CONVERSATION,
                SearchScopes.EVERYWHERE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void standaloneDocsHtmlEmbedsCurrentOpenApiSpec() throws IOException {
        var html = Files.readString(Path.of("docs/api.html"));
        var matcher = Pattern.compile("const __redoc_definition = (\\{.*?\\});", Pattern.DOTALL).matcher(html);
        assertThat(matcher.find())
                .as("docs/api.html embeds __redoc_definition JSON")
                .isTrue();

        JsonNode embedded = JsonMapper.builder().build().readTree(matcher.group(1));
        var yamlPaths = ((Map<String, Object>) root.get("paths")).keySet();
        var embeddedPaths = embedded.path("paths").propertyNames();
        assertThat(embeddedPaths)
                .as("docs/api.html paths match openapi.yaml — run ./docs/build-api-docs.sh if stale")
                .containsExactlyInAnyOrderElementsOf(yamlPaths);

        var embeddedSchemas = embedded.path("components").path("schemas").propertyNames();
        assertThat(embeddedSchemas)
                .as("docs/api.html schemas match openapi.yaml — run ./docs/build-api-docs.sh if stale")
                .containsExactlyInAnyOrderElementsOf(schemas.keySet());
    }

    @SuppressWarnings("unchecked")
    private static List<String> typeNames(Object declaredType) {
        if (declaredType instanceof String s) {
            return List.of(s);
        }
        if (declaredType instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }
}
