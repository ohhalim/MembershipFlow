package com.membershipflow.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.membershipflow.common.security.jwt.AccessTokenHandshakeInterceptor;
import com.membershipflow.common.security.jwt.JwtTokenProvider;
import com.membershipflow.common.security.jwt.StompAuthChannelInterceptor;
import com.membershipflow.member.entity.Member;
import com.membershipflow.member.entity.MemberRole;
import java.lang.reflect.Type;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.websocket.servlet.WebSocketServletAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.messaging.WebSocketStompClient;

@SpringBootTest(
        classes = WebSocketAlertDeliveryTest.TestApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "jwt.secret=websocket-delivery-test-secret-key-0123456789",
            "jwt.access-token-expiration=60000"
        })
class WebSocketAlertDeliveryTest {

    private static final String ALERT = "/user/queue/alert";

    @Configuration
    @ImportAutoConfiguration({
        ServletWebServerFactoryAutoConfiguration.class,
        DispatcherServletAutoConfiguration.class,
        WebSocketServletAutoConfiguration.class
    })
    @Import({
        WebSocketConfig.class,
        StompAuthChannelInterceptor.class,
        AccessTokenHandshakeInterceptor.class,
        JwtTokenProvider.class
    })
    static class TestApplication {}

    @LocalServerPort
    int port;

    @Autowired
    SimpMessagingTemplate messagingTemplate;

    @Autowired
    JwtTokenProvider jwtTokenProvider;

    private final List<StompSession> sessions = new ArrayList<>();

    @AfterEach
    void disconnect() {
        sessions.stream().filter(StompSession::isConnected).forEach(StompSession::disconnect);
    }

    @Test
    @DisplayName("로그인한 회원은 본인 알림을 받는다")
    void memberReceivesOwnAlert() throws Exception {
        BlockingQueue<Map<String, Object>> received = subscribe(connect(5L), ALERT);

        assertThat(sendUntilReceived(5L, received)).containsEntry("courseName", "테스트CC");
    }

    @Test
    @DisplayName("다른 회원의 알림은 받지 않는다")
    void memberDoesNotReceiveOthersAlert() throws Exception {
        BlockingQueue<Map<String, Object>> other = subscribe(connect(6L), ALERT);
        BlockingQueue<Map<String, Object>> owner = subscribe(connect(5L), ALERT);

        sendUntilReceived(5L, owner);

        assertThat(other.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/user/queue/alert", "/user/5/queue/alert", "/user/**", "/user/*/queue/alert", "/queue/**"
    })
    @DisplayName("로그인하지 않은 연결은 어떤 주소로도 회원 알림을 받지 못한다")
    void anonymousReceivesNothing(String destination) throws Exception {
        BlockingQueue<Map<String, Object>> anonymous = subscribe(connect(null), destination);
        BlockingQueue<Map<String, Object>> owner = subscribe(connect(5L), ALERT);

        sendUntilReceived(5L, owner);

        assertThat(anonymous.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/user/5/queue/alert", "/user/**", "/queue/**"})
    @DisplayName("로그인한 회원도 다른 회원의 주소는 구독하지 못한다")
    void memberCannotSubscribeToOthers(String destination) throws Exception {
        BlockingQueue<Map<String, Object>> other = subscribe(connect(6L), destination);
        BlockingQueue<Map<String, Object>> owner = subscribe(connect(5L), ALERT);

        sendUntilReceived(5L, owner);

        assertThat(other.poll(300, TimeUnit.MILLISECONDS)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/user/queue/alert", "/user/5/queue/alert", "/queue/alert"})
    @DisplayName("클라이언트가 보낸 메시지는 회원에게 전달되지 않는다")
    void clientSendIsDropped(String destination) throws Exception {
        BlockingQueue<Map<String, Object>> owner = subscribe(connect(5L), ALERT);
        sendUntilReceived(5L, owner);
        owner.clear();

        connect(null).send(destination, Map.of("courseName", "위조"));
        connect(6L).send(destination, Map.of("courseName", "위조"));

        Map<String, Object> next;
        while ((next = owner.poll(300, TimeUnit.MILLISECONDS)) != null) {
            assertThat(next).doesNotContainEntry("courseName", "위조");
        }
    }

    @ParameterizedTest
    @EnumSource(value = StompCommand.class, names = {"SEND", "MESSAGE"})
    @DisplayName("클라이언트가 직접 만든 프레임은 회원에게 전달되지 않는다")
    void clientFrameIsDropped(StompCommand command) throws Exception {
        BlockingQueue<Map<String, Object>> owner = subscribe(connect(5L), ALERT);
        sendUntilReceived(5L, owner);
        owner.clear();
        BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        WebSocketSession client = new StandardWebSocketClient().execute(new TextWebSocketHandler() {
            @Override
            protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                replies.add(message.getPayload());
            }
        }, new WebSocketHttpHeaders(), URI.create("ws://localhost:" + port + "/ws/websocket"))
                .get(5, TimeUnit.SECONDS);
        String body = "{\"courseName\":\"forged\"}";

        client.sendMessage(new TextMessage("CONNECT\naccept-version:1.2\nhost:localhost\n\n\0"));
        assertThat(replies.poll(5, TimeUnit.SECONDS)).startsWith("CONNECTED");
        client.sendMessage(new TextMessage(command + "\ndestination:/user/5/queue/alert\n"
                + "subscription:sub-0\nmessage-id:1\ncontent-type:application/json\n"
                + "content-length:" + body.length() + "\n\n" + body + "\0"));

        Map<String, Object> next;
        while ((next = owner.poll(500, TimeUnit.MILLISECONDS)) != null) {
            assertThat(next).doesNotContainEntry("courseName", "forged");
        }
        client.close();
    }

    private StompSession connect(Long memberId) throws Exception {
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new MappingJackson2MessageConverter());
        WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
        if (memberId != null) {
            headers.add("Cookie", "access_token=" + jwtTokenProvider.createAccessToken(member(memberId)));
        }
        StompSession session = client.connectAsync(
                        "ws://localhost:" + port + "/ws/websocket",
                        headers,
                        new StompSessionHandlerAdapter() {})
                .get(5, TimeUnit.SECONDS);
        sessions.add(session);
        return session;
    }

    private Member member(Long id) {
        Member member = Mockito.mock(Member.class);
        Mockito.when(member.getId()).thenReturn(id);
        Mockito.when(member.getEmail()).thenReturn("member" + id + "@example.com");
        Mockito.when(member.getName()).thenReturn("회원" + id);
        Mockito.when(member.getRole()).thenReturn(MemberRole.USER);
        return member;
    }

    private BlockingQueue<Map<String, Object>> subscribe(StompSession session, String destination) {
        BlockingQueue<Map<String, Object>> received = new LinkedBlockingQueue<>();
        session.subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return Map.class;
            }

            @Override
            @SuppressWarnings("unchecked")
            public void handleFrame(StompHeaders headers, Object payload) {
                received.add((Map<String, Object>) payload);
            }
        });
        return received;
    }

    private Map<String, Object> sendUntilReceived(
            Long memberId, BlockingQueue<Map<String, Object>> received) throws InterruptedException {
        for (int attempt = 0; attempt < 20; attempt++) {
            messagingTemplate.convertAndSendToUser(
                    memberId.toString(), "/queue/alert", Map.of("courseName", "테스트CC"));
            Map<String, Object> message = received.poll(200, TimeUnit.MILLISECONDS);
            if (message != null) {
                return message;
            }
        }
        throw new AssertionError("회원 " + memberId + "이(가) 알림을 받지 못했습니다");
    }
}
