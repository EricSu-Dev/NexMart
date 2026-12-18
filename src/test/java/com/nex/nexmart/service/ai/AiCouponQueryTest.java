package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.vo.coupon.CouponListVO;
import com.nex.nexmart.model.vo.coupon.MyCouponVO;
import com.nex.nexmart.service.ai.intent.ClaimableCouponsIntentHandler;
import com.nex.nexmart.service.ai.intent.CouponIntentHandler;
import com.nex.nexmart.service.intf.coupon.CouponService;
import com.nex.nexmart.service.intf.coupon.CouponUserService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiCouponQueryTest {
	@Test
	void weekFilterUsesNextMondayAsAnExclusiveEndAndKeepsCouponTerms() {
		LocalDateTime sunday = LocalDateTime.of(2026, 12, 13, 8, 0);
		var expiring = coupon("数码券", sunday.plusHours(10));
		expiring.setMinAmount(new BigDecimal("199.00"));
		expiring.setScopeDesc("单分类");
		expiring.setScopeName("数码");
		var nextWeek = coupon("下周券", sunday.toLocalDate().plusDays(1).atStartOfDay());
		var expired = coupon("已经到期", sunday);

		String answer = AiContextService.describeCoupons(List.of(nextWeek, expiring, expired), true, sunday);
		assertTrue(answer.contains("有效的优惠券有 1 张"));
		assertTrue(answer.contains("数码券 · 减 20 元 · 满 199 元可用 · 单分类「数码」 · 2026-12-13 18:00 到期"));
		assertFalse(answer.contains("下周券"));
		assertFalse(answer.contains("已经到期"));
	}

	@Test
	void classifierRoutesWeekQueryToTheCurrentUsersUnusedCoupons() {
		var classifier = new AiIntentClassifier(ChatClient.create(prompt -> new ChatResponse(List.of(
				new Generation(new AssistantMessage("""
						{"intents":["query_coupon"],"refundId":21,"couponExpiresThisWeek":true,"knowledgeNeeded":false}
						"""))))), new ObjectMapper());
		var intent = classifier.classify("我的哪些券本周到期", List.of());
		assertTrue(intent.isCouponExpiresThisWeek());
		assertNull(intent.getRefundId());
		var coupons = (CouponUserService) Proxy.newProxyInstance(CouponUserService.class.getClassLoader(),
				new Class<?>[]{CouponUserService.class}, (proxy, method, args) -> {
					assertEquals("getMyCoupons", method.getName());
					assertEquals(7L, args[0]);
					assertEquals(0, args[1]);
					assertNull(args[2]);
					return List.of();
				});
		var context = new AiContextService(null, null, null, null, null, coupons, null, null, null);
		assertTrue(new CouponIntentHandler(context).handle(intent, 7L).contains("本周到期"));
	}

	@Test
	void chatListsOnlyCenterCouponsThatTheCurrentAccountCanClaim() throws Exception {
		CouponListVO available = new CouponListVO();
		available.setReceivable(true);
		available.setName("文具券");
		available.setDiscountType(1);
		available.setMinAmount(new BigDecimal("100"));
		available.setDiscountAmount(new BigDecimal("20"));
		available.setScopeDesc("单分类");
		available.setScopeName("办公文具");
		available.setReceiveEnd(LocalDateTime.of(2026, 12, 20, 23, 59));
		available.setValidDays(7);
		CouponListVO unavailable = new CouponListVO();
		unavailable.setName("已达限领张数的券");
		unavailable.setReceivable(false);

		CouponService center = (CouponService) Proxy.newProxyInstance(CouponService.class.getClassLoader(),
				new Class<?>[]{CouponService.class}, (proxy, method, args) -> {
					assertEquals("getAvailableCoupons", method.getName());
					assertEquals(7L, args[0]);
					assertNull(args[1]);
					return List.of(unavailable, available);
				});
		var classifier = new AiIntentClassifier(ChatClient.create(prompt -> new ChatResponse(List.of(
				new Generation(new AssistantMessage("""
						{"intents":["query_claimable_coupons"],"knowledgeNeeded":false}
						"""))))), new ObjectMapper());
		var persistence = new AiChatPersistenceService(null, null, null) {
			@Override
			public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
				return List.of();
			}

			@Override
			public void saveTurn(Long userId, Long sessionId, String question, String answer) {
				assertEquals(7L, userId);
				assertEquals(31L, sessionId);
				assertFalse(answer.contains(unavailable.getName()));
			}
		};
		var chat = new AiChatService(null, null, null, null, null, classifier, persistence, new AiChatMemoryService(persistence, null, null, false),
				List.of(new ClaimableCouponsIntentHandler(center)));
		var initialize = AiChatService.class.getDeclaredMethod("initIntentHandlers");
		initialize.setAccessible(true);
		initialize.invoke(chat);

		var chunks = chat.chat(7L, 31L, "我现在还能领什么券？", null, null, null).collectList().block(Duration.ofSeconds(5));
		assertEquals("[DONE]", chunks.getLast());
		String answer = chunks.getFirst();
		assertTrue(answer.contains("领取 1 种优惠券"));
		assertTrue(answer.contains("文具券 · 满 100 元减 20 元 · 单分类「办公文具」"));
		assertTrue(answer.contains("2026-12-20 23:59 截止领取 · 领后 7 天内有效"));
	}

	private MyCouponVO coupon(String name, LocalDateTime expiration) {
		var coupon = new MyCouponVO();
		coupon.setName(name);
		coupon.setCouponType(1);
		coupon.setDiscountType(1);
		coupon.setDiscountAmount(new BigDecimal("20.00"));
		coupon.setExpireAt(expiration);
		return coupon;
	}
}
