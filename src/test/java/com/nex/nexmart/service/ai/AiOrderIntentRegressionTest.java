package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.order.Order;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiOrderIntentRegressionTest {
	private AiIntentClassifier classifier(String json) {
		return new AiIntentClassifier(ChatClient.create(prompt ->
				new ChatResponse(List.of(new Generation(new AssistantMessage(json))))), new ObjectMapper());
	}

	@Test
	void recognizesCountsButNotDaysMoneyOrItems() {
		var classifier = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"current\",\"knowledgeNeeded\":false}");
		for (String question : List.of("我有多少订单", "我有几笔待付款订单", "我的订单总数", "我有哪些订单")) {
			assertEquals("all", classifier.classify(question, List.of()).getOrderQueryScope(), question);
		}
		for (String question : List.of("我的订单还有几天能退货", "我的订单还有多少钱没退",
				"我的订单买了几件商品", "我的订单还有几天发货")) {
			assertNotEquals("all", classifier.classify(question, List.of()).getOrderQueryScope(), question);
		}
		var hallucinating = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"all\",\"knowledgeNeeded\":false}");
		assertEquals("current", hallucinating.classify("我的订单还有几天发货", List.of()).getOrderQueryScope());
	}

	@Test
	void normalizesUnreceivedStatusesAndRejectsInvalidModelStatus() {
		var classifier = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"all\",\"orderStatus\":3,\"knowledgeNeeded\":false}");
		for (String wording : List.of("没收到", "未收到", "未收货", "没收货", "没有收到", "没到货")) {
			var result = classifier.classify("我有多少订单" + wording, List.of());
			assertEquals(List.of(2, 3), result.getOrderStatuses(), wording);
		}
		assertEquals(List.of(3), classifier.classify("我有多少待收货订单", List.of()).getOrderStatuses());
		assertEquals(List.of(0), classifier.classify("我有几笔已取消订单", List.of()).getOrderStatuses());
		assertEquals(List.of(3), classifier.classify("查看相关订单", List.of()).getOrderStatuses());
		var refund = classifier.classify("我有多少订单还没收到退款", List.of());
		assertNotEquals("all", refund.getOrderQueryScope());
		assertTrue(refund.isRefundArrivalCount());
		assertFalse(refund.getIntents().contains("query_refund"));
		var invalid = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"all\",\"orderStatuses\":[7],\"knowledgeNeeded\":false}")
				.classify("查看相关订单", List.of());
		assertTrue(invalid.isClassificationFailed());
		assertNull(invalid.getOrderQueryScope());
		var invalidCount = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"all\",\"orderStatuses\":[7],\"knowledgeNeeded\":false}")
				.classify("我有多少订单待审核", List.of());
		assertNull(invalidCount.getOrderQueryScope());
	}

	@Test
	void offlineFallbackOnlyRunsClearOrderAndRefundQueries() {
		var classifier = new AiIntentClassifier(ChatClient.create(prompt -> { throw new IllegalStateException("offline"); }), new ObjectMapper());
		var orders = classifier.classify("我有几笔待付款订单", List.of());
		assertEquals("all", orders.getOrderQueryScope());
		assertEquals(List.of(1), orders.getOrderStatuses());
		assertFalse(orders.getKnowledgeNeeded());
		assertNotEquals("all", classifier.classify("我的订单还有几天发货", List.of()).getOrderQueryScope());
		for (String question : List.of("现在退货来得及吗", "这单过了七天了吗", "我的售后期限到什么时候", "最多能退多少")) {
			assertTrue(classifier.classify(question, List.of()).getIntents().contains("query_refund_eligibility"), question);
		}
	}

	@Test
	void preservesMultipleStatusesAndCurrentDetail() {
		var multi = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"all\",\"orderQueryMode\":\"count\",\"orderStatuses\":[2,3],\"knowledgeNeeded\":false}");
		assertEquals(List.of(2, 3), multi.classify("待发货和待收货的订单一共有多少笔？", List.of()).getOrderStatuses());
		assertEquals(List.of(2, 3), multi.classify("待收货和待发货加起来几笔？", List.of()).getOrderStatuses());
		var detail = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"current\",\"orderQueryMode\":\"detail\",\"knowledgeNeeded\":false}");
		assertEquals("current", detail.classify("查看订单详情", List.of()).getOrderQueryScope());
		assertEquals("all", detail.classify("查看全部订单", List.of()).getOrderQueryScope());
	}

	@Test
	void mixedRefundQuestionsKeepTheirDistinctMeanings() {
		var model = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"all\",\"orderQueryMode\":\"count\",\"orderStatuses\":[2,3],\"knowledgeNeeded\":true}");
		var result = model.classify("我有多少订单没收到货，退款规则是什么？", List.of());
		assertTrue(result.getIntents().contains("query_order"));
		assertFalse(result.getIntents().contains("query_refund"));
		assertTrue(result.getKnowledgeNeeded());
		var rules = classifier("{\"intents\":[],\"knowledgeNeeded\":true}").classify("如何申请售后？商城的售后期限是多久？", List.of());
		assertFalse(rules.getIntents().contains("query_refund_eligibility"));
	}

	@Test
	void offlineDetailAndAfterSalesWordingStaySeparate() {
		var offline = new AiIntentClassifier(ChatClient.create(prompt -> { throw new IllegalStateException("offline"); }), new ObjectMapper());
		assertEquals("current", offline.classify("查看订单详情", List.of()).getOrderQueryScope());
		for (String question : List.of("待发货和待收货的订单一共有多少笔？", "待收货和待发货加起来几笔？")) {
			var result = offline.classify(question, List.of());
			assertEquals("all", result.getOrderQueryScope());
			assertEquals(List.of(2, 3), result.getOrderStatuses());
		}
		assertEquals("all", offline.classify("查看订单列表", List.of()).getOrderQueryScope());
		assertFalse(offline.classify("如何申请售后？商城的售后期限是多久？", List.of()).getIntents().contains("query_refund_eligibility"));
		assertTrue(offline.classify("我的订单还能申请售后吗？", List.of()).getIntents().contains("query_refund_eligibility"));
		var progress = offline.classify("我的售后申请处理到哪了？", List.of());
		assertTrue(progress.getIntents().contains("query_refund"));
		assertFalse(progress.getIntents().contains("query_refund_eligibility"));
		var mixed = offline.classify("我有多少订单没收到货，退款规则是什么？", List.of());
		assertEquals(List.of(2, 3), mixed.getOrderStatuses());
		assertTrue(mixed.getKnowledgeNeeded());
	}

	@Test
	void refundTimingHasSeparateFallbackFromCountAndProgress() {
		var offline = new AiIntentClassifier(ChatClient.create(prompt -> { throw new IllegalStateException("offline"); }), new ObjectMapper());
		var count = offline.classify("我有多少笔退款还没到账？", List.of());
		assertTrue(count.isRefundArrivalCount());
		assertTrue(count.getIntents().isEmpty());
		var general = offline.classify("退款一般多久能够到账？", List.of());
		assertFalse(general.isRefundArrivalCount());
		assertTrue(general.getKnowledgeNeeded());
		assertTrue(general.getIntents().isEmpty());
		for (String question : List.of("我的退款还要等多少天？", "我的退款为什么还没到账？", "我的退款申请现在处理到哪一步了？")) {
			var personal = offline.classify(question, List.of());
			assertFalse(personal.isRefundArrivalCount(), question);
			assertEquals(List.of("query_refund"), personal.getIntents(), question);
			assertFalse(personal.getKnowledgeNeeded(), question);
		}
	}

	@Test
	void refundCountWithPointsDoesNotInheritAnOrderQueryFromTheModel() {
		var model = classifier("""
				{"intents":["query_order","query_refund","query_points"],"orderQueryScope":"all","orderQueryMode":"count","knowledgeNeeded":false}
				""");
		var result = model.classify("我有多少笔退款还没到账？另外我的积分余额是多少？", List.of());
		assertTrue(result.isRefundArrivalCount());
		assertNull(result.getOrderQueryScope());
		assertEquals(List.of("query_points"), result.getIntents());
	}

	@Test
	void refundDurationUnitsDoNotCountUnreceivedRefunds() {
		var progressModel = classifier("""
				{"intents":["query_refund"],"knowledgeNeeded":false}
				""");
		for (String question : List.of("我的退款还没到账还要等几个工作日？", "我的退款需要几个小时才能到账？",
				"我的退款还要等多少天？", "我的退款什么时候能到账？")) {
			var result = progressModel.classify(question, List.of());
			assertFalse(result.isRefundArrivalCount(), question);
			assertEquals(List.of("query_refund"), result.getIntents(), question);
		}
		var general = progressModel.classify("退款一般几个工作日到账？", List.of());
		assertFalse(general.isRefundArrivalCount());
		assertTrue(general.getKnowledgeNeeded());
		assertTrue(general.getIntents().isEmpty());
		for (String question : List.of("我有几笔退款还没到账？", "我有几个订单还没收到退款？", "有多少笔退款尚未到账？")) {
			var result = progressModel.classify(question, List.of());
			assertTrue(result.isRefundArrivalCount(), question);
			assertTrue(result.getIntents().isEmpty(), question);
		}
	}

	@Test
	void eligibilityRequiresOwnedOrderAndUsesTheExplicitOrAttachedOrder() throws Exception {
		var classifier = classifier("{\"intents\":[\"query_refund_eligibility\"],\"knowledgeNeeded\":false}");
		var context = new AiContextService(null, null, null, null, null, null, null, null, null) {
			@Override Order findCurrentOrder(Long user, Long id, boolean address) { return owned(user, id); }
			@Override Order findOrder(Long user, Long id, String number, boolean address) {
				return "NX202606001".equals(number) ? owned(user, 22L) : null;
			}
			@Override String describeCurrentOrder(Order order) { return "当前订单"; }
			private Order owned(Long user, Long id) {
				if (user != 7L || id == null || id == 99L) return null;
				var order = new Order(); order.setId(id); return order;
			}
		};
		var checked = new ArrayList<Long>();
		var eligibility = new AiRefundEligibilityService(null, null, null, null) {
			@Override public String describe(Long user, Long order) {
				assertEquals(7L, user); checked.add(order); return "核实订单 " + order;
			}
		};
		var updates = new ArrayList<Long>();
		var persistence = new AiChatPersistenceService(null, null, null) {
			@Override public List<AiMessage> loadRecent(Long u, Long s, int n) { return List.of(); }
			@Override public void saveTurn(Long u, Long s, String q, String answer) {}
			@Override public SessionSummary updateContext(Long u, Long s, com.nex.nexmart.model.entity.ai.AiSession.ContextType type, Long id) {
				updates.add(id); return null;
			}
		};
		var chat = new AiChatService(null, null, context, null, null, classifier, persistence, new AiChatMemoryService(persistence, null, null, false), List.of());
		Field field = AiChatService.class.getDeclaredField("refundEligibilityService");
		field.setAccessible(true); field.set(chat, eligibility);
		assertTrue(ask(chat, "现在退货来得及吗", null).contains("请先从我的订单选择"));
		assertTrue(ask(chat, "现在退货来得及吗", 99L).contains("找不到这笔订单"));
		assertTrue(ask(chat, "订单号 NX202606001 能退吗", 21L).contains("核实订单 22"));
		assertTrue(ask(chat, "售后期限到什么时候", 22L).contains("核实订单 22"));
		assertEquals(List.of(22L, 22L), checked);
		assertEquals(List.of(22L), updates);
	}

	@Test
	void mixedQuestionKeepsKnowledgeAndEligibility() {
		IntentResult result = classifier("{\"intents\":[\"query_refund_eligibility\",\"query_cart\"],\"knowledgeNeeded\":true}")
				.classify("这单还能退吗，商城的退货规则是什么，我购物车有什么", List.of());
		assertEquals(List.of("query_refund_eligibility", "query_cart"), result.getIntents());
		assertTrue(result.getKnowledgeNeeded());
	}

	@Test
	void currentOrderQuestionWithoutSelectionAsksForOrder() {
		var classifier = classifier("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"current\",\"knowledgeNeeded\":false}");
		var persistence = new AiChatPersistenceService(null, null, null) {
			@Override public List<AiMessage> loadRecent(Long u, Long s, int n) { return List.of(); }
			@Override public void saveTurn(Long u, Long s, String q, String answer) {}
		};
		var chat = new AiChatService(null, null, null, null, null, classifier, persistence, new AiChatMemoryService(persistence, null, null, false), List.of());
		assertTrue(ask(chat, "我的订单买了几件商品", null).contains("请先从我的订单选择"));
	}

	private String ask(AiChatService chat, String question, Long orderId) {
		return String.join("", chat.chat(7L, 31L, question, null, orderId, null)
				.collectList().block(Duration.ofSeconds(5)));
	}
}
