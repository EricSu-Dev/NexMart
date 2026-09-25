package com.nex.nexmart.service.ai;

import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.service.ai.intent.AiIntentHandler;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatServiceTest {
	private final ChatClient chatClient = mock(ChatClient.class);
	private final ChatClient.ChatClientRequestSpec request = mock(ChatClient.ChatClientRequestSpec.class);
	private final ChatClient.CallResponseSpec call = mock(ChatClient.CallResponseSpec.class);
	private final ChatClient.StreamResponseSpec stream = mock(ChatClient.StreamResponseSpec.class);
	private final AiKnowledgeService knowledge = mock(AiKnowledgeService.class);
	private final RagRetrievalService rag = mock(RagRetrievalService.class);
	private final AiIntentClassifier classifier = mock(AiIntentClassifier.class);
	private final AiChatPersistenceService persistence = mock(AiChatPersistenceService.class);
	private final AiIntentHandler couponHandler = mock(AiIntentHandler.class);
	private final AiIntentHandler pointsHandler = mock(AiIntentHandler.class);
	private AiChatService service;

	@BeforeEach
	void setUp() {
		when(chatClient.prompt()).thenReturn(request);
		when(request.system(anyString())).thenReturn(request);
		when(request.messages(anyList())).thenReturn(request);
		when(request.stream()).thenReturn(stream);
		when(persistence.loadRecent(anyLong(), eq(20))).thenReturn(List.of());
		when(knowledge.retrieveKnowledge(anyString())).thenReturn("退货规则参考资料");
		when(rag.search(anyString(), eq(3))).thenReturn(List.of());
		IntentResult defaultPlan = new IntentResult();
		defaultPlan.setIntents(List.of());
		defaultPlan.setKnowledgeNeeded(true);
		when(classifier.classify(anyString(), anyList())).thenReturn(defaultPlan);
		when(couponHandler.intent()).thenReturn("query_coupon");
		when(pointsHandler.intent()).thenReturn("query_points");
		service = new AiChatService(chatClient, knowledge, rag, classifier,
				persistence, List.of(couponHandler, pointsHandler));
		ReflectionTestUtils.invokeMethod(service, "initIntentHandlers");
	}

	@Test
	void savesOnlyCompletedAnswerAndOriginalQuestion() {
		when(stream.content()).thenReturn(Flux.just("您好", "，请问有什么需要帮助？"));

		assertEquals(List.of("您好", "，请问有什么需要帮助？", "[DONE]"),
				service.chat(7L, "怎么退货？").collectList().block());
		verify(persistence).saveTurn(7L, "怎么退货？", "您好，请问有什么需要帮助？");
	}

	@Test
	void stripsModelGeneratedDoneAcrossChunksAndStillSendsRealCompletion() {
		when(stream.content()).thenReturn(Flux.just("您好[", "D", "ONE", "]"));

		assertEquals(List.of("您好", "[DONE]"), service.chat(7L, "你好").collectList().block());
		verify(persistence).saveTurn(7L, "你好", "您好");
	}

	@Test
	void cancelledAnswerDoesNotBecomeChatHistory() {
		when(stream.content()).thenReturn(Flux.concat(Flux.just("半句"), Flux.never()));

		assertEquals(List.of("半句"), service.chat(7L, "问题").take(1).collectList().block());
		verify(persistence, never()).saveTurn(anyLong(), anyString(), anyString());
	}

	@Test
	void failedAnswerDoesNotBecomeChatHistory() {
		when(stream.content()).thenReturn(Flux.error(new IllegalStateException("provider failure")));

		List<String> chunks = service.chat(7L, "问题").collectList().block();
		assertEquals("[ERROR]", chunks.get(chunks.size() - 1));
		assertTrue(chunks.get(0).contains("暂时不可用"));
		verify(persistence, never()).saveTurn(anyLong(), anyString(), anyString());
	}

	@Test
	void emptyAnswerIsReportedAsFailure() {
		when(stream.content()).thenReturn(Flux.empty());
		List<String> reply = service.chat(7L, "问题").collectList().block();
		assertEquals("[ERROR]", reply.getLast());
		assertTrue(reply.getFirst().contains("暂时不可用"));
		verify(persistence, never()).saveTurn(anyLong(), anyString(), anyString());
	}

	@Test
	void successfulRagAnswerIncludesSourceAndPersistsIt() {
		RagChunk chunk = new RagChunk("rules#1-0", "退货与退款",
				"rag/nexmart-rules.md#退货与退款", 0, "订单完成后 7 天内可申请退货退款。");
		RagChunk unrelated = new RagChunk("rules#2-0", "积分与签到",
				"rag/nexmart-rules.md#积分与签到", 0, "签到获得积分。");
		when(rag.search(eq("几天内能退货？"), eq(3))).thenReturn(List.of(
				new RagHit(chunk, 0.8), new RagHit(unrelated, 0.5)));
		when(stream.content()).thenReturn(Flux.just("7 天内可申请。[1]"));

		List<String> reply = service.chat(7L, "几天内能退货？").collectList().block();
		assertTrue(reply.get(1).contains("参考来源：[1] 退货与退款"));
		assertFalse(reply.get(1).contains("rag/nexmart-rules.md"));
		assertFalse(reply.get(1).contains("积分与签到"));
		verify(knowledge, never()).retrieveKnowledge(anyString());
		verify(persistence).saveTurn(eq(7L), eq("几天内能退货？"), contains("参考来源"));
	}

	@Test
	void ignoresModelSourceListAndAppendsOnlyOneReadableSource() {
		RagChunk chunk = new RagChunk("rules#1-0", "支付与订单超时",
				"rag/nexmart-rules.md#支付与订单超时", 0, "待付款订单超过 15 分钟自动取消。");
		when(rag.search(anyString(), eq(3))).thenReturn(List.of(new RagHit(chunk, 0.9)));
		when(stream.content()).thenReturn(Flux.just("可以主动取消。[1]\n\n参", "考来源：[1] 支付与订单超时",
				"（rag/nexmart-rules.md#支付与订单超时）"));

		String answer = String.join("", service.chat(7L, "可以自己取消吗？").collectList().block());
		assertEquals(1, answer.split("参考来源：", -1).length - 1);
		assertFalse(answer.contains("rag/nexmart-rules.md"));
		verify(persistence).saveTurn(eq(7L), eq("可以自己取消吗？"), argThat(saved ->
				saved.split("参考来源：", -1).length == 2 && !saved.contains("rag/")));
	}

	@Test
	void mixedQuestionQueriesBothBusinessHandlersWithoutRuleSearch() {
		IntentResult plan = new IntentResult();
		plan.setIntents(List.of("query_coupon", "query_points"));
		plan.setKnowledgeNeeded(false);
		when(classifier.classify(anyString(), anyList())).thenReturn(plan);
		when(couponHandler.handle(eq(plan), eq(7L))).thenReturn("可用券 2 张");
		when(pointsHandler.handle(eq(plan), eq(7L))).thenReturn("积分 50 分");
		when(stream.content()).thenReturn(Flux.just("您有券和积分。"));

		service.chat(7L, "我的优惠券和积分还有多少？").collectList().block();
		verify(couponHandler).handle(plan, 7L);
		verify(pointsHandler).handle(plan, 7L);
		verifyNoInteractions(rag, knowledge);
		@SuppressWarnings("unchecked")
		var messages = org.mockito.ArgumentCaptor.forClass(List.class);
		verify(request).messages(messages.capture());
		String prompt = messages.getValue().getLast().toString();
		assertTrue(prompt.contains("可用券 2 张"));
		assertTrue(prompt.contains("积分 50 分"));
	}

	@Test
	void mixedRuleAndLiveQuestionUsesBothBusinessDataAndRag() {
		IntentResult plan = new IntentResult();
		plan.setIntents(List.of("query_coupon"));
		plan.setKnowledgeNeeded(true);
		when(classifier.classify(anyString(), anyList())).thenReturn(plan);
		when(couponHandler.handle(eq(plan), eq(7L))).thenReturn("可用券 2 张");
		RagChunk chunk = new RagChunk("rules#1-0", "优惠券与促销",
				"rag/nexmart-rules.md#优惠券与促销", 0, "订单券不与促销叠加。");
		when(rag.search(anyString(), eq(3))).thenReturn(List.of(new RagHit(chunk, 0.9)));
		when(stream.content()).thenReturn(Flux.just("有 2 张；订单券不能与促销叠加。[1]"));

		List<String> reply = service.chat(7L, "我的券有几张，能和促销一起用吗？").collectList().block();
		verify(couponHandler).handle(plan, 7L);
		verify(rag).search(anyString(), eq(3));
		assertTrue(reply.stream().anyMatch(part -> part.contains("参考来源")));
		@SuppressWarnings("unchecked")
		var messages = org.mockito.ArgumentCaptor.forClass(List.class);
		verify(request).messages(messages.capture());
		String prompt = messages.getValue().getLast().toString();
		assertTrue(prompt.contains("可用券 2 张"));
		assertTrue(prompt.contains("订单券不与促销叠加"));
	}

	@Test
	void classifierFailureExplicitlyMarksLiveDataUnavailable() {
		IntentResult plan = new IntentResult();
		plan.setIntents(List.of());
		plan.setKnowledgeNeeded(true);
		plan.setClassificationFailed(true);
		when(classifier.classify(anyString(), anyList())).thenReturn(plan);
		when(stream.content()).thenReturn(Flux.just("请到我的订单查看。"));

		service.chat(7L, "我的订单现在怎样？").collectList().block();
		@SuppressWarnings("unchecked")
		var messages = org.mockito.ArgumentCaptor.forClass(List.class);
		verify(request).messages(messages.capture());
		assertTrue(messages.getValue().getLast().toString().contains("未能查询实时业务数据"));
	}

	@Test
	void restoresRecentConversationFromDatabase() {
		AiMessage oldQuestion = new AiMessage();
		oldQuestion.setRole(1);
		oldQuestion.setContent("我的订单呢？");
		AiMessage oldAnswer = new AiMessage();
		oldAnswer.setRole(2);
		oldAnswer.setContent("第二笔待发货。");
		when(persistence.loadRecent(7L, 20)).thenReturn(List.of(oldQuestion, oldAnswer));
		when(stream.content()).thenReturn(Flux.just("第二笔待发货。"));

		service.chat(7L, "那第二笔呢？").collectList().block();
		@SuppressWarnings("unchecked")
		var history = org.mockito.ArgumentCaptor.forClass(List.class);
		verify(classifier).classify(eq("那第二笔呢？"), history.capture());
		assertEquals(2, history.getValue().size());
		assertTrue(history.getValue().getLast().toString().contains("第二笔待发货"));
	}

	@Test
	void persistenceFailureReturnsError() {
		when(stream.content()).thenReturn(Flux.just("已生成回答"));
		doThrow(new IllegalStateException("db unavailable"))
				.when(persistence).saveTurn(7L, "问题", "已生成回答");
		List<String> reply = service.chat(7L, "问题").collectList().block();
		assertEquals("[ERROR]", reply.getLast());
		assertTrue(reply.stream().anyMatch(part -> part.contains("历史保存失败")));
		verify(persistence).saveTurn(7L, "问题", "已生成回答");
	}
}
