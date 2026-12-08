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

import java.time.LocalDateTime;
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

    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 12, 7, 10, 0);

    @Test
    void testOnDataSendsCheckedMessageWithoutRewritingFields() {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        AckRequest ack = mock(AckRequest.class);
        String text = "a<b，List<String>，&lt;script&gt;，<script>文字示例</script>";
        ImmutableChatMessage message = message("message-1", "session-1", WindSessionMessageActor.ofUser("user-1"), CREATED,
                List.of(ChatMessageContent.text(text)));

        new DefaultChatMessageHandler(sender).onData(client, message, ack);

        ArgumentCaptor<WindSessionMessage> delivered = ArgumentCaptor.forClass(WindSessionMessage.class);
        verify(sender).sendMessage(delivered.capture());
        ImmutableChatMessage accepted = (ImmutableChatMessage) delivered.getValue();
        assertNotSame(message, accepted);
        assertEquals(message, accepted);
        assertEquals(text, accepted.getBody().getFirst().content());
        verify(ack).sendAckData(message.getId());
        verify(client, never()).disconnect();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidMessages")
    void testOnDataRejectsMalformedMessageBeforeSending(String scenario, ImmutableChatMessage message) {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        SocketIONamespace namespace = mock(SocketIONamespace.class);
        AckRequest ack = mock(AckRequest.class);
        when(client.getNamespace()).thenReturn(namespace);
        when(namespace.getName()).thenReturn("/chat");

        assertDoesNotThrow(() -> new DefaultChatMessageHandler(sender).onData(client, message, ack), scenario);

        verifyNoInteractions(sender, ack);
        verify(client).disconnect();
    }

    private static Stream<Arguments> invalidMessages() {
        WindSessionMessageActor sender = WindSessionMessageActor.ofUser("user-1");
        List<ChatMessageContent> text = List.of(ChatMessageContent.text("正文"));
        return Stream.of(
                Arguments.of("空消息", null),
                Arguments.of("缺少消息标识", message(" ", "session-1", sender, CREATED, text)),
                Arguments.of("缺少会话", message("message-1", " ", sender, CREATED, text)),
                Arguments.of("缺少发送者", message("message-1", "session-1", null, CREATED, text)),
                Arguments.of("缺少时间", message("message-1", "session-1", sender, null, text)),
                Arguments.of("缺少正文", message("message-1", "session-1", sender, CREATED, null)),
                Arguments.of("空白文本", message("message-1", "session-1", sender, CREATED, List.of(ChatMessageContent.text(" \n")))),
                Arguments.of("危险附件协议", message("message-1", "session-1", sender, CREATED, List.of(ChatMessageContent.file("javascript:alert(1)")))));
    }

    private static ImmutableChatMessage message(String id, String sessionId, WindSessionMessageActor sender,
                                                LocalDateTime created, List<ChatMessageContent> body) {
        return ImmutableChatMessage.builder().id(id).sessionId(sessionId).sender(sender).gmtCreate(created).sequenceId(7L).body(body).build();
    }
}
