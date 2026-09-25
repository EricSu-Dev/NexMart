package com.nex.nexmart.security;

import com.nex.nexmart.model.entity.User;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

@Component
@RequiredArgsConstructor
public class WebSocketTicketInterceptor implements HandshakeInterceptor {
    public static final String USER_ID = "authenticatedUserId";
    public static final String IS_ADMIN = "authenticatedAdmin";

    private final WebSocketTicketService tickets;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Map<String, Object> attributes) {
        String path = request.getURI().getPath();
        String channel = "/ws/order".equals(path) ? "order" : "/ws/cs/websocket".equals(path) ? "cs" : null;
        if (channel == null) {
            response.setStatusCode(HttpStatus.NOT_FOUND);
            return false;
        }
        String ticket = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams().getFirst("ticket");
        User user = tickets.consume(ticket, channel);
        if (user == null) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        attributes.put(USER_ID, user.getId());
        attributes.put(IS_ADMIN, WebSocketTicketService.isAdmin(user));
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler handler, Exception exception) { }
}
