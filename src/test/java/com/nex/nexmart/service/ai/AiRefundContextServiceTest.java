package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.mapper.base.ReturnOrderMapper;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import com.nex.nexmart.service.ai.intent.RefundIntentHandler;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiRefundContextServiceTest {
	@BeforeAll
	static void initializeReturnOrderMapping() {
		MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "refund-context-test");
		assistant.setCurrentNamespace(ReturnOrderMapper.class.getName());
		TableInfoHelper.initTableInfo(assistant, ReturnOrder.class);
	}

	@Test
	void distinguishesApprovedAndProcessingAmountsFromCompletedRefunds() {
		String approved = AiRefundContextService.formatContext(refund(ReturnOrderStatusConstant.APPROVED));
		assertTrue(approved.contains("待发起退款"));
		assertTrue(approved.contains("申请退款金额：100.00 元"));
		assertTrue(approved.contains("商家核定退款金额：80.00 元"));
		assertFalse(approved.contains("已退款金额"));

		String processing = AiRefundContextService.formatContext(refund(ReturnOrderStatusConstant.REFUND_PROCESSING));
		assertTrue(processing.contains("退款处理中"));
		assertFalse(processing.contains("已退款金额"));

		String refunded = AiRefundContextService.formatContext(refund(ReturnOrderStatusConstant.REFUNDED));
		assertTrue(refunded.contains("已退款金额：80.00 元"));
		assertTrue(refunded.contains("到原支付渠道核对"));
	}

	@Test
	void excludesApplicationEvidenceAndContactDetailsFromRejectedRefundContext() {
		ReturnOrder refund = refund(ReturnOrderStatusConstant.REJECTED);
		refund.setRejectReason("凭证信息不完整，请联系 13800138000 或 buyer@example.test");
		refund.setReason("未发给模型的申请备注");
		refund.setImages("https://example.test/private-proof.png");

		String context = AiRefundContextService.formatContext(refund);
		assertTrue(context.contains("凭证信息不完整"));
		assertTrue(context.contains("联系人工客服"));
		assertFalse(context.contains("13800138000"));
		assertFalse(context.contains("buyer@example.test"));
		assertFalse(context.contains("private-proof.png"));
		assertFalse(context.contains("未发给模型的申请备注"));
		assertFalse(context.contains("商家核定退款金额"));
	}

	@Test
	void checksRefundOwnershipBeforeStartingModelOrHistoryWork() {
		ReturnOrderMapper mapper = (ReturnOrderMapper) Proxy.newProxyInstance(ReturnOrderMapper.class.getClassLoader(),
				new Class<?>[]{ReturnOrderMapper.class}, (proxy, method, arguments) -> {
					assertEquals("selectOne", method.getName());
					assertOwnedQuery((LambdaQueryWrapper<?>) arguments[0]);
					return null;
				});
		var chat = new AiChatService(null, null, null, new AiRefundContextService(mapper), null, null, null, new AiChatMemoryService(null, null, null, false), List.of());
		assertEquals(List.of("找不到这笔退款，请从订单详情重新打开。", "[DONE]"),
				chat.chat(7L, 31L, "这笔退款到哪一步了？", null, null, 21L).collectList().block(Duration.ofSeconds(5)));
	}

	@Test
	void refundListForAnOrderUsesBothOwnerAndOrderId() {
		ReturnOrderMapper mapper = (ReturnOrderMapper) Proxy.newProxyInstance(ReturnOrderMapper.class.getClassLoader(),
				new Class<?>[]{ReturnOrderMapper.class}, (proxy, method, arguments) -> {
					var query = (LambdaQueryWrapper<?>) arguments[0];
					assertTrue(query.getSqlSegment().contains("user_id ="));
					assertTrue(query.getSqlSegment().contains("order_id ="));
					assertEquals(Set.of(7L, 101L), Set.copyOf(query.getParamNameValuePairs().values()));
					return List.of();
				});
		assertEquals("当前订单暂无退款申请记录。", new AiRefundContextService(mapper).queryRefunds(7L, 101L));
	}

	@Test
	void chatAsksWhichOwnedRefundToOpenBeforeShowingAmounts() throws Exception {
		ReturnOrder first = refund(ReturnOrderStatusConstant.REFUNDED);
		first.setId(21L);
		first.setCreatedAt(LocalDateTime.of(2026, 12, 10, 8, 0));
		ReturnOrder second = refund(ReturnOrderStatusConstant.REFUND_PROCESSING);
		second.setId(20L);
		ReturnOrderMapper mapper = (ReturnOrderMapper) Proxy.newProxyInstance(ReturnOrderMapper.class.getClassLoader(),
				new Class<?>[]{ReturnOrderMapper.class}, (proxy, method, arguments) -> {
					var query = (LambdaQueryWrapper<?>) arguments[0];
					String conditions = query.getSqlSegment();
					assertTrue(conditions.contains("user_id ="));
					var values = Set.copyOf(query.getParamNameValuePairs().values());
					if ("selectList".equals(method.getName())) {
						assertEquals(Set.of(7L), values);
						assertTrue(conditions.contains("ORDER BY created_at DESC,id DESC"));
						assertTrue(conditions.contains("LIMIT 6"));
						return List.of(first, second);
					}
					assertEquals("selectOne", method.getName());
					assertTrue(conditions.contains(" AND id ="));
					assertTrue(values.contains(7L));
					return values.contains(21L) ? first : null;
				});
		var classifier = new AiIntentClassifier(ChatClient.create(prompt -> new ChatResponse(List.of(
				new Generation(new AssistantMessage("""
						{"intents":["query_refund"],"refundId":21,"knowledgeNeeded":false}
						"""))))), new ObjectMapper());
		List<String> savedReplies = new ArrayList<>();
		List<Long> selectedRefunds = new ArrayList<>();
		var persistence = new AiChatPersistenceService(null, null, null) {
			@Override
			public SessionSummary updateContext(Long userId, Long sessionId, AiSession.ContextType type, Long contextId) {
				assertEquals(7L, userId);
				assertEquals(31L, sessionId);
				assertEquals(AiSession.ContextType.REFUND, type);
				selectedRefunds.add(contextId);
				return null;
			}

			@Override
			public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
				return List.of();
			}

			@Override
			public void saveTurn(Long userId, Long sessionId, String question, String answer) {
				assertEquals(7L, userId);
				assertEquals(31L, sessionId);
				savedReplies.add(answer);
			}
		};
		var refunds = new AiRefundContextService(mapper);
		var chat = new AiChatService(null, null, null, refunds, null, classifier, persistence, new AiChatMemoryService(persistence, null, null, false),
				List.of(new RefundIntentHandler(refunds)));
		var initialize = AiChatService.class.getDeclaredMethod("initIntentHandlers");
		initialize.setAccessible(true);
		initialize.invoke(chat);

		var choices = chat.chat(7L, 31L, "我申请的退款到哪了？", null, null, null).collectList().block(Duration.ofSeconds(5));
		assertTrue(choices.getFirst().contains("退款编号 #21"));
		assertTrue(choices.getFirst().contains("#20"));
		assertFalse(choices.getFirst().contains("已退款金额"));
		assertEquals("[DONE]", choices.getLast());
		var details = chat.chat(7L, 31L, "退款编号 #21", null, null, 20L).collectList().block(Duration.ofSeconds(5));
		assertTrue(details.getFirst().contains("已退款金额：80.00 元"));
		assertEquals("[DONE]", details.getLast());
		var followUp = chat.chat(7L, 31L, "那这笔退款到账了吗？", null, null, selectedRefunds.getFirst())
				.collectList().block(Duration.ofSeconds(5));
		assertEquals(details, followUp);
		var foreign = chat.chat(7L, 31L, "退款编号 #90", null, null, selectedRefunds.getFirst())
				.collectList().block(Duration.ofSeconds(5));
		assertTrue(foreign.getFirst().contains("找不到该编号对应的本人退款"));
		assertEquals(List.of(21L), selectedRefunds);
		assertEquals(List.of(choices.getFirst(), details.getFirst(), followUp.getFirst(), foreign.getFirst()), savedReplies);

		var waiting = chat.chat(7L, 31L, "我的退款还要等多少天？", null, null, 21L)
				.collectList().block(Duration.ofSeconds(5)).getFirst();
		assertTrue(waiting.contains("退款编号：#21"));
		assertTrue(waiting.contains("无法核实实际到账日期"));
		for (String question : List.of("我的退款为什么还没到账？", "我的退款申请现在处理到哪一步了？")) {
			var answer = chat.chat(7L, 31L, question, null, null, 21L).collectList().block(Duration.ofSeconds(5)).getFirst();
			assertTrue(answer.contains("商城显示已完成退款"));
			assertTrue(answer.contains("原支付渠道"));
		}
	}

	private void assertOwnedQuery(LambdaQueryWrapper<?> query) {
		String conditions = query.getSqlSegment();
		assertTrue(conditions.contains("user_id ="));
		assertTrue(conditions.contains(" AND id ="));
		assertEquals(Set.of(7L, 21L), Set.copyOf(query.getParamNameValuePairs().values()));
	}

	private ReturnOrder refund(int status) {
		return ReturnOrder.builder().status(status).expectedRefundAmount(new BigDecimal("100.00"))
				.actualRefundAmount(new BigDecimal("80.00")).build();
	}
}
