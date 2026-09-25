package com.nex.nexmart.config;

import com.nex.nexmart.websocket.CsWebSocketHandler;
import com.nex.nexmart.websocket.OrderWebSocketHandler;
import com.nex.nexmart.security.WebSocketTicketInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

	@Autowired
	private OrderWebSocketHandler orderWebSocketHandler;
	@Autowired
	private CsWebSocketHandler csWebSocketHandler;
	@Autowired
	private WebSocketTicketInterceptor ticketInterceptor;
	@Value("${app.cors.allowed-origin-patterns:http://localhost:5173,http://127.0.0.1:5173,https://nexmart.tech}")
	private String allowedOriginPatterns;

	@Override
	public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
		String[] origins = java.util.Arrays.stream(allowedOriginPatterns.split(","))
				.map(String::trim).filter(s -> !s.isEmpty()).toArray(String[]::new);
		registry.addHandler(orderWebSocketHandler, "/ws/order")
				.addInterceptors(ticketInterceptor).setAllowedOriginPatterns(origins);
		registry.addHandler(csWebSocketHandler, "/ws/cs/websocket")
				.addInterceptors(ticketInterceptor).setAllowedOriginPatterns(origins);
	}
}
