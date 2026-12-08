package com.wind.integration.im.handler;

import com.corundumstudio.socketio.AckRequest;
import com.corundumstudio.socketio.SocketIOClient;
import com.wind.common.exception.DefaultExceptionCode;
import com.wind.websocket.command.ImmutableMessageRevokeCommand;
import com.wind.websocket.core.WindSessionMessageSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.LocalDateTime;
import java.util.stream.Stream;

import static com.wind.integration.im.WindImConstants.CHAT_MESSAGE_REVOKE_FAILURE_EVENT;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class DefaultRevokeMessageCommandHandlerTests {

    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 12, 7, 10, 0);

    @Test
    void testOnDataForwardsValidCommandUnchanged() {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        AckRequest ack = mock(AckRequest.class);
        ImmutableMessageRevokeCommand command = new ImmutableMessageRevokeCommand("message-1", "session-1", "user-1", CREATED);

        assertDoesNotThrow(() -> new DefaultRevokeMessageCommandHandler(sender).onData(client, command, ack));

        verify(sender).sendMessage(command);
        verify(ack).sendAckData(command.getId());
    }

    @ParameterizedTest
    @MethodSource("invalidCommands")
    void testOnDataRejectsMalformedCommandWithoutSuccessAck(ImmutableMessageRevokeCommand command) {
        WindSessionMessageSender sender = mock(WindSessionMessageSender.class);
        SocketIOClient client = mock(SocketIOClient.class);
        AckRequest ack = mock(AckRequest.class);

        assertDoesNotThrow(() -> new DefaultRevokeMessageCommandHandler(sender).onData(client, command, ack));

        verifyNoInteractions(sender, ack);
        verify(client).sendEvent(CHAT_MESSAGE_REVOKE_FAILURE_EVENT, DefaultExceptionCode.COMMON_ERROR);
    }

    private static Stream<ImmutableMessageRevokeCommand> invalidCommands() {
        return Stream.of(null,
                new ImmutableMessageRevokeCommand(" ", "session-1", "user-1", CREATED),
                new ImmutableMessageRevokeCommand("message-1", " ", "user-1", CREATED),
                new ImmutableMessageRevokeCommand("message-1", "session-1", " ", CREATED),
                new ImmutableMessageRevokeCommand("message-1", "session-1", "user-1", null));
    }
}
