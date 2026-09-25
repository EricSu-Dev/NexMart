package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class AiIntentClassifierTest {
	private final ChatClient client = mock(ChatClient.class);
	private final ChatClient.ChatClientRequestSpec request = mock(ChatClient.ChatClientRequestSpec.class);
	private final ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
	private final AiIntentClassifier classifier = new AiIntentClassifier(client, new ObjectMapper());

	@BeforeEach
	void setUp() {
		when(client.prompt()).thenReturn(request);
		when(request.system(anyString())).thenReturn(request);
		when(request.user(anyString())).thenReturn(request);
		when(request.call()).thenReturn(call);
	}

	@Test
	void acceptsMultipleDistinctIntentsAndKnowledgeFlag() {
		when(call.content()).thenReturn("""
			```json
			{"intents":["query_coupon","query_points","query_coupon"],"keyword":null,"orderNo":null,"knowledgeNeeded":false}
			```
			""");
		var plan = classifier.classify("我的券和积分还有多少？", List.of());
		assertEquals(List.of("query_coupon", "query_points"), plan.getIntents());
		assertFalse(plan.getKnowledgeNeeded());
	}

	@Test
	void includesRecentConversationButRemovesOldCitation() {
		when(call.content()).thenReturn("{" +
				"\"intents\":[\"query_order\"],\"keyword\":null,\"orderNo\":null,\"knowledgeNeeded\":false}");
		List<Message> history = List.of(new UserMessage("我的订单呢？"),
				new AssistantMessage("第一笔待付款，第二笔待收货。\n\n参考来源：[1] 订单规则"));
		var plan = classifier.classify("那第二笔呢？", history);
		assertEquals(List.of("query_order"), plan.getIntents());
		var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(request).user(prompt.capture());
		assertTrue(prompt.getValue().contains("第二笔待收货"));
		assertFalse(prompt.getValue().contains("参考来源"));
	}

	@Test
	void rejectsUnknownIntentAndFallsBackToKnowledgeOnly() {
		when(call.content()).thenReturn("{" +
				"\"intents\":[\"delete_order\"],\"knowledgeNeeded\":false}");
		var plan = classifier.classify("取消订单", List.of());
		assertTrue(plan.getIntents().isEmpty());
		assertTrue(plan.getKnowledgeNeeded());
		assertTrue(plan.isClassificationFailed());
	}

	@Test
	void validatesOrderNumberAndProductKeyword() {
		when(call.content()).thenReturn("{" +
				"\"intents\":[\"query_order\",\"query_product\"],\"orderNo\":\"SK202609230001\",\"keyword\":\" 华为 HUAWEI \",\"knowledgeNeeded\":false}");
		var plan = classifier.classify("这个订单和华为手机", List.of());
		assertEquals("SK202609230001", plan.getOrderNo());
		assertEquals("华为 HUAWEI", plan.getKeyword());
	}
}
