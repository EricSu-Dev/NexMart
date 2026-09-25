package com.nex.nexmart.security;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;

import java.net.URI;
import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class WebSocketTicketInterceptorTest {
    @Test
    void forgedUserIdAndRoleWithoutTicketAreRejected() {
        WebSocketTicketService tickets = mock(WebSocketTicketService.class);
        WebSocketTicketInterceptor interceptor = new WebSocketTicketInterceptor(tickets);
        ServerHttpRequest request = mock(ServerHttpRequest.class);
        ServerHttpResponse response = mock(ServerHttpResponse.class);
        when(request.getURI()).thenReturn(URI.create("https://example.com/ws/cs/websocket?userId=1&role=ROLE_ADMIN"));

        assertThat(interceptor.beforeHandshake(request, response, mock(WebSocketHandler.class), new HashMap<>()))
                .isFalse();
        verify(response).setStatusCode(HttpStatus.UNAUTHORIZED);
        verify(tickets).consume(null, "cs");
    }
}
