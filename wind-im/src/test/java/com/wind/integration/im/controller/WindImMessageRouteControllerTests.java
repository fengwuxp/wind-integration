package com.wind.integration.im.controller;

import com.wind.common.exception.BaseException;
import com.wind.integration.im.connection.LocalSocketClientConnection;
import com.wind.integration.im.model.request.RouteMessageRequest;
import com.wind.websocket.chat.ChatMessageContent;
import com.wind.websocket.chat.ImmutableChatMessage;
import com.wind.websocket.command.ImmutableMessageRevokeCommand;
import com.wind.websocket.command.ImmutableSessionStatusChangedCommand;
import com.wind.websocket.core.WindSessionMessage;
import com.wind.websocket.core.WindSessionMessageActor;
import com.wind.websocket.core.WindSocketSession;
import com.wind.websocket.core.WindSocketSessionRegistry;
import com.wind.websocket.core.WindSocketSessionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WindImMessageRouteControllerTests {

    private LocalSocketClientConnection connection;
    private WindSocketSession session;
    private WindImMessageRouteController controller;

    @BeforeEach
    void setUp() {
        WindSocketSessionRegistry registry = mock(WindSocketSessionRegistry.class);
        session = mock(WindSocketSession.class);
        connection = mock(LocalSocketClientConnection.class);
        when(registry.getSession("session-1")).thenReturn(session);
        when(session.getUserConnectionWithDeviceType("receiver-1", "WEB")).thenReturn(connection);
        controller = new WindImMessageRouteController(registry);
    }

    @Test
    void testRouteChatPreservesPlainTextWithoutRepeatedHtmlProcessing() {
        String text = "a<b，List<String>，&lt;b&gt;文字&lt;/b&gt;，<script>示例</script>";
        ImmutableChatMessage message = chat(text);

        assertDoesNotThrow(() -> controller.routeChatMessage(request(message)));

        ArgumentCaptor<Object> delivered = ArgumentCaptor.forClass(Object.class);
        verify(connection).send(delivered.capture());
        ImmutableChatMessage accepted = (ImmutableChatMessage) delivered.getValue();
        assertEquals(text, accepted.getBody().getFirst().content());
        assertEquals(message.getId(), accepted.getId());
        assertEquals(message.getSender(), accepted.getSender());
        assertEquals(message.getGmtCreate(), accepted.getGmtCreate());
    }

    @Test
    void testRouteRevokePreservesValidatedCommand() {
        ImmutableMessageRevokeCommand message = new ImmutableMessageRevokeCommand("message-1", "session-1", "user-1", LocalDateTime.now());

        assertDoesNotThrow(() -> controller.routeRevoked(request(message)));

        ArgumentCaptor<Object> delivered = ArgumentCaptor.forClass(Object.class);
        verify(connection).send(delivered.capture());
        assertEquals(message, delivered.getValue());
    }

    @Test
    void testRouteStatusForwardsSystemNotification() {
        ImmutableSessionStatusChangedCommand message = ImmutableSessionStatusChangedCommand.suspended("session-1");

        assertDoesNotThrow(() -> controller.routeSessionStatusChanged(request(message)));

        ArgumentCaptor<Object> delivered = ArgumentCaptor.forClass(Object.class);
        verify(connection).send(delivered.capture());
        ImmutableSessionStatusChangedCommand accepted = (ImmutableSessionStatusChangedCommand) delivered.getValue();
        assertEquals(message.getId(), accepted.getId());
        assertEquals(message.getSessionId(), accepted.getSessionId());
        assertEquals(WindSocketSessionStatus.SUSPENDED, accepted.getStatus());
        assertEquals(message.getSender(), accepted.getSender());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("validMessages")
    void testRouteRejectsEnvelopeSessionMismatch(String scenario, WindSessionMessage payload) {
        RouteMessageRequest<WindSessionMessage> request = new RouteMessageRequest<>("other-session", payload, "receiver-1", "WEB", Map.of());

        assertThrows(BaseException.class, () -> route(request), scenario);

        verifyNoInteractions(connection);
    }

    @Test
    void testRouteRejectsUserForgedStatusNotification() {
        ImmutableSessionStatusChangedCommand message = new ImmutableSessionStatusChangedCommand("status-1", "session-1",
                WindSessionMessageActor.ofUser("user-1"), WindSocketSessionStatus.SUSPENDED, LocalDateTime.now());

        assertThrows(IllegalArgumentException.class, () -> controller.routeSessionStatusChanged(request(message)));

        verifyNoInteractions(connection);
    }

    @Test
    void testRouteRejectsMissingStatus() {
        ImmutableSessionStatusChangedCommand message = new ImmutableSessionStatusChangedCommand("status-1", "session-1",
                WindSessionMessageActor.ofSystem("system"), null, LocalDateTime.now());

        assertThrows(IllegalArgumentException.class, () -> controller.routeSessionStatusChanged(request(message)));

        verifyNoInteractions(connection);
    }

    @Test
    void testRouteRejectsNullPayload() {
        assertThrows(IllegalArgumentException.class, () -> controller.routeChatMessage(request(null)));
        verifyNoInteractions(connection);
    }

    @Test
    void testRouteRejectsMissingRecipient() {
        ImmutableChatMessage message = chat("正文");
        assertThrows(BaseException.class,
                () -> controller.routeChatMessage(new RouteMessageRequest<>("session-1", message, " ", "WEB", Map.of())));
        verifyNoInteractions(connection);
    }

    private static Stream<Arguments> validMessages() {
        return Stream.of(
                Arguments.of("聊天", chat("正文")),
                Arguments.of("撤回", new ImmutableMessageRevokeCommand("message-1", "session-1", "user-1", LocalDateTime.now())),
                Arguments.of("状态通知", ImmutableSessionStatusChangedCommand.suspended("session-1")));
    }

    private void route(RouteMessageRequest<WindSessionMessage> request) {
        WindSessionMessage payload = request.payload();
        if (payload instanceof ImmutableChatMessage message) {
            controller.routeChatMessage(new RouteMessageRequest<>(request.sessionId(), message, request.receiveUserId(), request.receiveClientDeviceType(), request.metadata()));
        } else if (payload instanceof ImmutableMessageRevokeCommand command) {
            controller.routeRevoked(new RouteMessageRequest<>(request.sessionId(), command, request.receiveUserId(), request.receiveClientDeviceType(), request.metadata()));
        } else if (payload instanceof ImmutableSessionStatusChangedCommand command) {
            controller.routeSessionStatusChanged(new RouteMessageRequest<>(request.sessionId(), command, request.receiveUserId(), request.receiveClientDeviceType(), request.metadata()));
        }
    }

    private static ImmutableChatMessage chat(String text) {
        return ImmutableChatMessage.builder().id("message-1").sessionId("session-1")
                .sender(WindSessionMessageActor.ofUser("user-1")).gmtCreate(LocalDateTime.now())
                .body(List.of(ChatMessageContent.text(text))).build();
    }

    private static <T> RouteMessageRequest<T> request(T payload) {
        return new RouteMessageRequest<>("session-1", payload, "receiver-1", "WEB", Map.of());
    }
}
