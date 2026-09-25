package com.nex.nexmart.service.impl.cs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.core.toolkit.support.SFunction;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.cs.CsMessage;
import com.nex.nexmart.model.entity.cs.CsSession;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.UserService;
import com.nex.nexmart.service.intf.cs.CsSessionService;
import com.nex.nexmart.service.intf.order.OrderItemService;
import com.nex.nexmart.service.intf.order.OrderService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.websocket.CsWebSocketSessionManager;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CsMessageServiceImplTest {
	@Test
	void sessionWithoutMessagesHasNoLastMessagePreview() {
		CsMessageServiceImpl service = spy(new CsMessageServiceImpl(
				mock(CsSessionService.class), mock(ProductService.class), mock(OrderService.class),
				mock(OrderItemService.class), mock(UserService.class),
				mock(CsWebSocketSessionManager.class), new ObjectMapper(), mock(PromotionService.class)));
		@SuppressWarnings("unchecked")
		LambdaQueryChainWrapper<CsMessage> query = mock(LambdaQueryChainWrapper.class);
		doReturn(query).when(service).lambdaQuery();
		when(query.eq(any(), any())).thenReturn(query);
		when(query.orderByDesc(any(SFunction.class))).thenReturn(query);
		when(query.last("LIMIT 1")).thenReturn(query);
		when(query.one()).thenReturn(null);

		Map<Long, CsMessage> result = ReflectionTestUtils.invokeMethod(service, "getLastMessageMap", List.of(11L));

		assertThat(result).isEmpty();
	}

    @Test
    void userCannotReadOrAcknowledgeAnotherUsersSession() {
        CsSessionService sessions = mock(CsSessionService.class);
        CsSession session = new CsSession();
        session.setId(11L);
        session.setUserId(2L);
        when(sessions.getById(11L)).thenReturn(session);
        CsMessageServiceImpl service = new CsMessageServiceImpl(
                sessions, mock(ProductService.class), mock(OrderService.class),
                mock(OrderItemService.class), mock(UserService.class),
                mock(CsWebSocketSessionManager.class), new ObjectMapper(), mock(PromotionService.class));

        assertThatThrownBy(() -> service.getMessages(11L, 1, 3L))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.getUnreadCount(11L, 3L))
                .isInstanceOf(BusinessException.class);
    }
}
