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

package ai.intellistream.chat.mcp;

import ai.intellistream.chat.domain.Channel;
import ai.intellistream.chat.domain.ChannelType;
import ai.intellistream.chat.domain.Conversation;
import ai.intellistream.chat.domain.ConversationMessage;
import ai.intellistream.chat.domain.ConversationType;
import ai.intellistream.chat.domain.Message;
import ai.intellistream.chat.domain.User;
import ai.intellistream.chat.security.CurrentUser;
import ai.intellistream.chat.security.RateLimiter;
import ai.intellistream.chat.security.ResourceNotFoundException;
import ai.intellistream.chat.service.AttachmentService;
import ai.intellistream.chat.service.ChannelService;
import ai.intellistream.chat.service.ConversationService;
import ai.intellistream.chat.service.Durability;
import ai.intellistream.chat.service.MarkdownRenderer;
import ai.intellistream.chat.service.MessageService;
import ai.intellistream.chat.service.PollService;
import ai.intellistream.chat.service.ReactionService;
import ai.intellistream.chat.service.SearchService;
import ai.intellistream.chat.service.UserService;
import ai.intellistream.chat.web.ChannelAlertPublisher;
import ai.intellistream.chat.web.ConversationAlertPublisher;
import ai.intellistream.chat.web.LinkPreviews;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.Principal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class McpControllerTest {

    private ChannelService channelService;
    private MessageService messageService;
    private ConversationService conversationService;
    private ConversationAlertPublisher convAlerts;
    private SimpMessagingTemplate broker;
    private CurrentUser currentUser;
    private McpController controller;
    private MockMvc mvc;
    private User alice;

    @BeforeEach
    void setUp() {
        channelService = mock(ChannelService.class);
        messageService = mock(MessageService.class);
        conversationService = mock(ConversationService.class);
        var searchService = mock(SearchService.class);
        var userService = mock(UserService.class);
        var reactionService = mock(ReactionService.class);
        var attachmentService = mock(AttachmentService.class);
        var pollService = mock(PollService.class);
        var markdown = mock(MarkdownRenderer.class);
        broker = mock(SimpMessagingTemplate.class);
        var channelAlerts = mock(ChannelAlertPublisher.class);
        convAlerts = mock(ConversationAlertPublisher.class);
        var linkPreviews = mock(LinkPreviews.class);
        var rateLimiter = new RateLimiter();

        when(markdown.render(any())).thenReturn("<p>rendered</p>");
        when(markdown.renderInConversation(any())).thenReturn("<p>rendered</p>");

        alice = new User("kc-alice", "alice", "alice@example.com", "Alice");
        ReflectionTestUtils.setField(alice, "id", 10L);
        currentUser = mock(CurrentUser.class);
        when(currentUser.resolve(any(Principal.class))).thenReturn(alice);

        var dispatcher = new McpToolDispatcher(
                channelService, messageService, conversationService, searchService, userService,
                reactionService, attachmentService, pollService, markdown, broker,
                channelAlerts, convAlerts, linkPreviews, rateLimiter);
        controller = new McpController(dispatcher, currentUser, rateLimiter, null, true);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static Principal principal() {
        return () -> "alice";
    }

    @Test
    void handlesInitializeNotificationsPingAndToolsList() throws Exception {
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}
                                """))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.result.protocolVersion").value("2025-03-26"))
                .andExpect(jsonPath("$.result.serverInfo.name").value("intellistream-chat"));

        // Notification (no id) -> 202 Accepted
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .andExpect(status().isAccepted());

        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":\"p-1\",\"method\":\"ping\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("p-1"));

        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools[*].name", hasItem("send_channel_message")))
                .andExpect(jsonPath("$.result.tools[*].name", hasItem("send_direct_message")))
                .andExpect(jsonPath("$.result.tools[*].name", hasItem("whoami")));

        mvc.perform(get("/mcp").principal(principal()))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "POST, DELETE"));

        mvc.perform(delete("/mcp").principal(principal()))
                .andExpect(status().isNoContent());
    }

    @Test
    void executesWhoamiAndSendChannelMessageAndMapsErrorsSafely() throws Exception {
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"whoami","arguments":{}}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(false))
                .andExpect(jsonPath("$.result.content[0].text", containsString("\"username\":\"alice\"")));

        var general = new Channel("general", "General", "Team chat", ChannelType.PUBLIC, alice);
        ReflectionTestUtils.setField(general, "id", 42L);
        var saved = new Message(general, alice, "Build #99 succeeded!");
        ReflectionTestUtils.setField(saved, "id", 101L);
        when(channelService.listForUser(alice)).thenReturn(List.of(general));
        when(messageService.postWithMentions(general, alice, "Build #99 succeeded!"))
                .thenReturn(new MessageService.Posted(saved, List.of(), Durability.alreadyCommitted()));

        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{
                                  "name":"send_channel_message",
                                  "arguments":{"channel_name":"#general","body":"Build #99 succeeded!"}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(false))
                .andExpect(jsonPath("$.result.content[0].text", containsString("\"id\":101")));
        verify(broker).convertAndSend(eq("/topic/channels/42"), any(Object.class));

        // AccessDeniedException becomes a clean MCP tool error (isError: true) without distinguishing
        // inaccessible rooms from nonexistent ones
        when(channelService.requireById(99L)).thenThrow(new AccessDeniedException("Not a member"));
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{
                                  "name":"send_channel_message",
                                  "arguments":{"channel_id":99,"body":"hi"}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text").value("Not found or not accessible."));

        // Malformed JSON -> -32700 Parse Error
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value(McpProtocol.PARSE_ERROR));

        // Unknown tool -> -32602 Invalid Params per MCP spec
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"nope\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(McpProtocol.INVALID_PARAMS));
    }

    @Test
    void preservesNumericJsonRpcIdValidatesTypesCapsBodySizeAndAlertsSelfDm() throws Exception {
        // Numeric id must serialize as a JSON number ("id":1), never a string ("id":"1").
        var rawInit = mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(rawInit).contains("\"id\":1");
        assertThat(rawInit).doesNotContain("\"id\":\"1\"");

        // Invalid JSON-RPC id (boolean/object) -> 400 INVALID_REQUEST
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":true,\"method\":\"ping\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value(McpProtocol.INVALID_REQUEST));

        // Non-string argument -> clean MCP tool error (isError: true), not 500 JsonNodeException
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{
                                  "name":"send_channel_message",
                                  "arguments":{"channel_id":1,"body":12345}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text", containsString("body must be a string")));

        // Contradictory parent_message_id + channel_id rejected cleanly
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{
                                  "name":"send_channel_message",
                                  "arguments":{"channel_id":1,"parent_message_id":99,"body":"hi"}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text", containsString("Do not combine")));

        // Null exception message does not throw NPE in toolTextResult
        when(channelService.requireById(77L)).thenThrow(new IllegalArgumentException((String) null));
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":9,"method":"tools/call","params":{
                                  "name":"send_channel_message",
                                  "arguments":{"channel_id":77,"body":"hi"}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text").value("Request failed."));

        // Oversized stream (> 64 KiB, chunked / no Content-Length) -> 413 Content Too Large
        var huge = "{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"ping\",\"pad\":\"" + "x".repeat(70_000) + "\"}";
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(huge))
                .andExpect(status().isContentTooLarge())
                .andExpect(jsonPath("$.error.code").value(McpProtocol.INVALID_REQUEST));

        // Declared Content-Length > 64 KiB is pre-rejected BEFORE getInputStream() is ever called
        var preRejectReq = new org.springframework.mock.web.MockHttpServletRequest("POST", "/mcp") {
            @Override public long getContentLengthLong() { return McpController.MAX_BODY_BYTES + 100L; }
            @Override public jakarta.servlet.ServletInputStream getInputStream() {
                throw new AssertionError("getInputStream() must not be opened when Content-Length exceeds cap");
            }
        };
        var preRejectResp = controller.handle(preRejectReq, principal());
        assertThat(preRejectResp.getStatusCode().value()).isEqualTo(413);
        assertThat(preRejectResp.getBody()).contains(String.valueOf(McpProtocol.INVALID_REQUEST));

        // Chunked / unknown Content-Length (-1) stream stops reading at MAX_BODY_BYTES + 1 bytes
        var bytesRead = new java.util.concurrent.atomic.AtomicInteger();
        var chunkedReq = new org.springframework.mock.web.MockHttpServletRequest("POST", "/mcp") {
            @Override public long getContentLengthLong() { return -1L; }
            @Override public jakarta.servlet.ServletInputStream getInputStream() {
                var backing = new java.io.ByteArrayInputStream("x".repeat(512 * 1024).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                return new jakarta.servlet.ServletInputStream() {
                    @Override public boolean isFinished() { return backing.available() == 0; }
                    @Override public boolean isReady() { return true; }
                    @Override public void setReadListener(jakarta.servlet.ReadListener readListener) {}
                    @Override public int read() { int b = backing.read(); if (b != -1) bytesRead.incrementAndGet(); return b; }
                    @Override public int read(byte[] b, int off, int len) {
                        int n = backing.read(b, off, len);
                        if (n > 0) bytesRead.addAndGet(n);
                        return n;
                    }
                };
            }
        };
        var chunkedResp = controller.handle(chunkedReq, principal());
        assertThat(chunkedResp.getStatusCode().value()).isEqualTo(413);
        assertThat(bytesRead.get()).isEqualTo(McpController.MAX_BODY_BYTES + 1);

        // Overflowing 128-bit integer rejected cleanly (no silent 64-bit modulo wrap)
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":12,"method":"tools/call","params":{
                                  "name":"get_channel_messages",
                                  "arguments":{"channel_id":999999999999999999999999999}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text", containsString("64-bit integer")));

        // Mutually exclusive channel_id + channel_name rejected cleanly
        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":13,"method":"tools/call","params":{
                                  "name":"send_channel_message",
                                  "arguments":{"channel_id":1,"channel_name":"general","body":"hi"}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text", containsString("not both")));

        // Self-DM triggers alertSelf so the owner gets a live toast/sound/badge
        var selfConv = new Conversation(ConversationType.DIRECT, null, alice.getId() + ":" + alice.getId(), alice);
        ReflectionTestUtils.setField(selfConv, "id", 55L);
        var selfMsg = new ConversationMessage(selfConv, alice, "Task finished!");
        ReflectionTestUtils.setField(selfMsg, "id", 88L);
        when(conversationService.directBetween(alice, alice)).thenReturn(selfConv);
        when(conversationService.post(selfConv, alice, "Task finished!")).thenReturn(selfMsg);

        mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"jsonrpc":"2.0","id":11,"method":"tools/call","params":{
                                  "name":"send_direct_message",
                                  "arguments":{"username":"alice","body":"Task finished!"}
                                }}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(false));
        verify(convAlerts).alertSelf(selfConv, selfMsg);
        verify(convAlerts, never()).alert(selfConv, selfMsg);
    }

    @Test
    void disabledMcpReturns404NoStoreAndOuterRateLimitReturns429() throws Exception {
        var disabledCtrl = new McpController(mock(McpToolDispatcher.class), currentUser, new RateLimiter(), null, false);
        var disabledMvc = MockMvcBuilders.standaloneSetup(disabledCtrl).build();
        disabledMvc.perform(get("/mcp").principal(principal()))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"));
        disabledMvc.perform(delete("/mcp").principal(principal()))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"));
        disabledMvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("Cache-Control", "no-store"));

        // Outer 300/min POST /mcp cap triggers 429 Too Many Requests with Retry-After: 60.
        var limitedCtrl = new McpController(mock(McpToolDispatcher.class), currentUser, new RateLimiter(), null, true);
        var limitedMvc = MockMvcBuilders.standaloneSetup(limitedCtrl).build();
        for (int i = 0; i < 300; i++) {
            limitedMvc.perform(post("/mcp")
                            .principal(principal())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                    .andExpect(status().isOk());
        }
        limitedMvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":301,\"method\":\"ping\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "60"))
                .andExpect(jsonPath("$.error.code").value(McpProtocol.INVALID_REQUEST));
    }

    @Test
    void missingRoomAndInaccessibleRoomReturnIdenticalErrorText() throws Exception {
        var hiddenChannel = new Channel("secret", "Secret", null, ChannelType.PRIVATE, alice);
        ReflectionTestUtils.setField(hiddenChannel, "id", 100L);
        when(channelService.requireById(100L)).thenReturn(hiddenChannel);
        when(messageService.recent(hiddenChannel, alice, 20))
                .thenThrow(new AccessDeniedException("Not a member of this channel."));
        when(messageService.postWithMentions(hiddenChannel, alice, "probe"))
                .thenThrow(new AccessDeniedException("Join the channel before posting."));
        when(channelService.requireById(999L))
                .thenThrow(new ResourceNotFoundException("Channel not found: 999"));

        var readHidden = callToolText("get_channel_messages", "{\"channel_id\":100}");
        var readMissing = callToolText("get_channel_messages", "{\"channel_id\":999}");
        assertThat(readHidden).isEqualTo(readMissing).isEqualTo("Not found or not accessible.");

        var sendHidden = callToolText("send_channel_message", "{\"channel_id\":100,\"body\":\"probe\"}");
        var sendMissing = callToolText("send_channel_message", "{\"channel_id\":999,\"body\":\"probe\"}");
        assertThat(sendHidden).isEqualTo(sendMissing).isEqualTo("Not found or not accessible.");

        var hiddenConv = new Conversation(ConversationType.DIRECT, null, "1:2", alice);
        ReflectionTestUtils.setField(hiddenConv, "id", 200L);
        when(conversationService.requireById(200L)).thenReturn(hiddenConv);
        when(conversationService.recent(hiddenConv, alice, 20))
                .thenThrow(new AccessDeniedException("Not a participant in this conversation."));
        when(conversationService.post(hiddenConv, alice, "probe"))
                .thenThrow(new AccessDeniedException("Not a participant in this conversation."));
        when(conversationService.requireById(888L))
                .thenThrow(new ResourceNotFoundException("Conversation not found: 888"));

        var readHiddenConv = callToolText("get_conversation_messages", "{\"conversation_id\":200}");
        var readMissingConv = callToolText("get_conversation_messages", "{\"conversation_id\":888}");
        assertThat(readHiddenConv).isEqualTo(readMissingConv).isEqualTo("Not found or not accessible.");

        var sendHiddenConv = callToolText("send_direct_message", "{\"conversation_id\":200,\"body\":\"probe\"}");
        var sendMissingConv = callToolText("send_direct_message", "{\"conversation_id\":888,\"body\":\"probe\"}");
        assertThat(sendHiddenConv).isEqualTo(sendMissingConv).isEqualTo("Not found or not accessible.");
    }

    private String callToolText(String toolName, String argsJson) throws Exception {
        var responseBody = mvc.perform(post("/mcp")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                                + toolName + "\",\"arguments\":" + argsJson + "}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andReturn().getResponse().getContentAsString();
        return McpProtocol.WIRE_MAPPER.readTree(responseBody)
                .path("result").path("content").get(0).path("text").asString();
    }
}
