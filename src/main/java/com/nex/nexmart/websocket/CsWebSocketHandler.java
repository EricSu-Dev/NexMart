package com.nex.nexmart.websocket;

import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.security.WebSocketTicketInterceptor;
import com.nex.nexmart.service.intf.cs.CsMessageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

@Component
public class CsWebSocketHandler extends TextWebSocketHandler {

	@Autowired
	private CsWebSocketSessionManager sessionManager;

	@Autowired
	private CsMessageService csMessageService;

	//根据用户角色建立连接
	@Override
	public void afterConnectionEstablished(WebSocketSession session) {
		Long userId = getUserId(session);
		String role = getRole(session);

		if (role.equals(UserRoleConstants.STRING_ROLE_ADMIN) || role.equals(UserRoleConstants.STRING_ROLE_BOSS)) {
			sessionManager.addAdmin(userId, session);
			System.out.println("管理员连接客服WebSocket: " + userId + " role: " + role);
		} else {
			sessionManager.addUser(userId, session);
			System.out.println("用户连接客服WebSocket: " + userId);
		}
	}
	@Override
	protected void handleTextMessage(WebSocketSession session, TextMessage message) {
		// 消息收发交给 CsMessageService 处理
		csMessageService.handleMessage(session, message.getPayload());
	}

	@Override
	public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
		Long userId = getUserId(session);
		String role = getRole(session);
		if (role.equals(UserRoleConstants.STRING_ROLE_ADMIN) || role.equals(UserRoleConstants.STRING_ROLE_BOSS)) {
			sessionManager.removeAdmin(userId, session);
		} else {
			sessionManager.removeUser(userId, session);
		}
	}


	// 握手验证后写入的身份信息，不能从客户端 URL 参数读取。
	private Long getUserId(WebSocketSession session) {
		return (Long) session.getAttributes().get(WebSocketTicketInterceptor.USER_ID);
	}

	// 角色同样来自服务器验证的握手属性。
	private String getRole(WebSocketSession session) {
		return Boolean.TRUE.equals(session.getAttributes().get(WebSocketTicketInterceptor.IS_ADMIN))
				? UserRoleConstants.STRING_ROLE_ADMIN : UserRoleConstants.STRING_ROLE_USER;
	}
}
