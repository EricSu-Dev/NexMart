package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.ReturnOrderMapper;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiHandoffServiceTest {
	@Test
	void summarizesOnlyRecentAccountHistoryAndAddsVerifiedOrderAfterTheModelCall() {
		Order order = new Order();
		order.setId(91L);
		order.setOrderNo("NX-000091");
		OrderMapper orders = ownedLookup(OrderMapper.class, Order.class, 91L, order);
		var history = history(message(1, "我想确认什么时候发货，可以联系 me@example.test"),
				message(2, "目前请查看待发货记录。\n收货地址：自造地址样例三单元"));
		ChatClient model = ChatClient.create(prompt -> {
			String input = prompt.getUserMessage().getText();
			assertTrue(input.contains("什么时候发货"));
			assertTrue(input.contains("待发货记录"));
			assertFalse(input.contains("me@example.test"));
			assertFalse(input.contains("自造地址样例三单元"));
			assertFalse(input.contains("NX-000091"));
			return reply("用户咨询发货时间，AI 已建议查看订单状态。请人工核实发货安排。");
		});

		var draft = new AiHandoffService(history, orders, null, model, new ObjectMapper()).prepare(7L, 91L, null);

		assertNull(draft.notice());
		assertTrue(draft.content().contains("当前页面关联订单 NX-000091"));
		assertTrue(draft.content().contains("请人工核实发货安排"));
	}

	@Test
	void doesNotIncludeAnUnverifiedRefundOrCallTheModelWhenThereIsNoConversation() {
		ReturnOrderMapper refunds = ownedLookup(ReturnOrderMapper.class, ReturnOrder.class, 21L, null);
		var draft = new AiHandoffService(history(), null, refunds, null, new ObjectMapper()).prepare(7L, null, 21L);

		assertTrue(draft.content().isEmpty());
		assertTrue(draft.notice().contains("暂无已保存"));
	}

	@Test
	void fallsBackToTheRedactedQuestionWhenTheModelFails() {
		var history = history(message(1, "想了解退款进度，联系电话是 13800138000"));
		ChatClient unavailable = ChatClient.create(prompt -> { throw new IllegalStateException("offline"); });

		var draft = new AiHandoffService(history, null, null, unavailable, new ObjectMapper()).prepare(7L, null, null);

		assertTrue(draft.notice().contains("摘要暂未生成"));
		assertTrue(draft.content().contains("想了解退款进度"));
		assertFalse(draft.content().contains("13800138000"));
	}

	private static AiChatPersistenceService history(AiMessage... messages) {
		return new AiChatPersistenceService(null, null, null) {
			@Override
			public List<AiMessage> loadRecent(Long userId, int limit) {
				assertEquals(7L, userId);
				assertEquals(10, limit);
				return List.of(messages);
			}
		};
	}

	private static AiMessage message(int role, String content) {
		AiMessage message = new AiMessage();
		message.setRole(role);
		message.setContent(content);
		return message;
	}

	private static <T> T ownedLookup(Class<T> type, Class<?> entity, Long id, Object result) {
		var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), type.getName());
		assistant.setCurrentNamespace(type.getName());
		TableInfoHelper.initTableInfo(assistant, entity);
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
			assertEquals("selectOne", method.getName());
			var query = (LambdaQueryWrapper<?>) args[0];
			assertTrue(query.getSqlSegment().contains("user_id ="));
			assertTrue(query.getParamNameValuePairs().containsValue(7L));
			assertTrue(query.getParamNameValuePairs().containsValue(id));
			return result;
		}));
	}

	private static ChatResponse reply(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}
}
