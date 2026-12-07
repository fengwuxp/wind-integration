package com.wind.integration.im.handler;

import com.corundumstudio.socketio.AckRequest;
import com.corundumstudio.socketio.SocketIOClient;
import com.corundumstudio.socketio.SocketIONamespace;
import com.wind.websocket.chat.ChatMessageContent;
import com.wind.websocket.chat.ImmutableChatMessage;
import com.wind.websocket.core.WindSessionMessage;
import com.wind.websocket.core.WindSessionMessageActor;
import com.wind.websocket.core.WindSessionMessageSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DefaultChatMessageHandlerTests {

    @Test
    void testOnDataSendsSanitizedContentAndAcknowledges() {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        AckRequest ack = mock(AckRequest.class);
        String input = "正文<script>alert(1)</script><img src=x onerror=alert(1)>结束";
        ImmutableChatMessage message = ImmutableChatMessage.builder()
                .id("sanitized-message")
                .sender(WindSessionMessageActor.ofUser("user-1"))
                .sessionId("session-1")
                .body(List.of(ChatMessageContent.text("你好"),
                        ChatMessageContent.text(input)))
                .build();
        DefaultChatMessageHandler handler = new DefaultChatMessageHandler(sender);

        handler.onData(client, message, ack);

        ArgumentCaptor<WindSessionMessage> delivered = ArgumentCaptor.forClass(WindSessionMessage.class);
        verify(sender).sendMessage(delivered.capture());
        ImmutableChatMessage sanitized = (ImmutableChatMessage) delivered.getValue();
        assertNotSame(message, sanitized);
        assertEquals(List.of(ChatMessageContent.text("你好"), ChatMessageContent.text("正文结束")), sanitized.getBody());
        assertEquals(input, message.getBody().get(1).content());
        assertEquals(message.getId(), sanitized.getId());
        assertEquals(message.getSender(), sanitized.getSender());
        assertEquals(message.getSessionId(), sanitized.getSessionId());
        verify(ack).sendAckData(message.getId());
        verify(client, never()).disconnect();
    }

    @Test
    void testOnDataPreservesPlainTextAndDecodesHtmlEntities() {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        AckRequest ack = mock(AckRequest.class);
        String text = "你好🙂，1 < 2，A&B，\"引号\"\n字面实体：&lt;script&gt;";
        ImmutableChatMessage message = ImmutableChatMessage.builder()
                .id("accepted-message")
                .sender(WindSessionMessageActor.ofUser("user-1"))
                .sessionId("session-1")
                .body(List.of(ChatMessageContent.text(text)))
                .build();
        DefaultChatMessageHandler handler = new DefaultChatMessageHandler(sender);

        handler.onData(client, message, ack);

        ArgumentCaptor<WindSessionMessage> delivered = ArgumentCaptor.forClass(WindSessionMessage.class);
        verify(sender).sendMessage(delivered.capture());
        String expected = "你好🙂，1 < 2，A&B，\"引号\"\n字面实体：<script>";
        assertEquals(expected, ((ImmutableChatMessage) delivered.getValue()).getBody().getFirst().content());
        assertEquals(text, message.getBody().getFirst().content());
        verify(ack).sendAckData(message.getId());
        verify(client, never()).disconnect();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedMessages")
    void testOnDataDisconnectsMalformedMessage(String scenario, ImmutableChatMessage message) {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        SocketIONamespace namespace = mock(SocketIONamespace.class);
        AckRequest ack = mock(AckRequest.class);
        when(client.getNamespace()).thenReturn(namespace);
        when(namespace.getName()).thenReturn("/chat");
        DefaultChatMessageHandler handler = new DefaultChatMessageHandler(sender);

        assertDoesNotThrow(() -> handler.onData(client, message, ack), scenario);

        verifyNoInteractions(sender, ack);
        verify(client).disconnect();
    }

    @Test
    void testOnDataRejectsDangerousAttachmentWithoutSendingOrAcknowledging() {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        SocketIONamespace namespace = mock(SocketIONamespace.class);
        AckRequest ack = mock(AckRequest.class);
        when(client.getNamespace()).thenReturn(namespace);
        when(namespace.getName()).thenReturn("/chat");
        ImmutableChatMessage message = ImmutableChatMessage.builder()
                .id("unsafe-attachment")
                .sender(WindSessionMessageActor.ofUser("user-1"))
                .sessionId("session-1")
                .body(List.of(ChatMessageContent.text("附件"), ChatMessageContent.file("javascript:alert(1)")))
                .build();
        DefaultChatMessageHandler handler = new DefaultChatMessageHandler(sender);

        assertDoesNotThrow(() -> handler.onData(client, message, ack));

        verifyNoInteractions(sender, ack);
        verify(client).disconnect();
    }

    private static Stream<Arguments> malformedMessages() {
        ImmutableChatMessage missingBody = ImmutableChatMessage.builder()
                .id("missing-body")
                .sender(WindSessionMessageActor.ofUser("user-1"))
                .sessionId("session-1")
                .build();
        ImmutableChatMessage emptyAfterSanitizing = ImmutableChatMessage.builder()
                .id("empty-after-sanitizing")
                .sessionId("session-1")
                .body(List.of(ChatMessageContent.text("<script>alert(1)</script>")))
                .build();
        return Stream.of(Arguments.of("消息对象为空", null), Arguments.of("消息正文缺失", missingBody),
                Arguments.of("净化后内容为空", emptyAfterSanitizing));
    }
}
