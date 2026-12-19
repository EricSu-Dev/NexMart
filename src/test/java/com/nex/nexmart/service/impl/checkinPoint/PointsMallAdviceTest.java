package com.nex.nexmart.service.impl.checkinPoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.PointsMallItemMapper;
import com.nex.nexmart.mapper.UserPointsMapper;
import com.nex.nexmart.model.entity.checkinPoint.UserPoints;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.vo.checkinPoint.PointsMallItemVO;
import com.nex.nexmart.model.vo.checkinPoint.PointsRedemptionVO;
import com.nex.nexmart.service.ai.AiPointsMallService;
import com.nex.nexmart.service.intf.PointsMallItemService;
import com.nex.nexmart.service.intf.checkinPoint.UserPointsService;
import com.nex.nexmart.service.intf.coupon.CouponService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PointsMallAdviceTest {
	private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 10, 12, 0);

	@Test
	void calculatesTheGapAndAllowsExactBalanceWithUnlimitedStock() {
		Coupon coupon = coupon();
		var insufficient = PointsMallItemServiceImpl.redemptionOption(item(1L, 100), coupon, 72, 0, NOW);
		assertEquals(28, insufficient.missingPoints());
		assertFalse(insufficient.redeemable());

		coupon.setTotal(-1);
		coupon.setRemained(0);
		var exact = PointsMallItemServiceImpl.redemptionOption(item(1L, 100), coupon, 100, 0, NOW);
		assertEquals(0, exact.missingPoints());
		assertTrue(exact.redeemable());
	}

	@Test
	void checksTimeStockAndAccountLimitEvenWithEnoughPoints() {
		Coupon coupon = coupon();
		var item = item(1L, 100);
		assertEquals("已达领取上限",
				PointsMallItemServiceImpl.redemptionOption(item, coupon, 100, 1, NOW).couponBlocker());

		coupon.setRemained(0);
		assertEquals("已抢光",
				PointsMallItemServiceImpl.redemptionOption(item, coupon, 100, 0, NOW).couponBlocker());

		coupon.setRemained(5);
		coupon.setReceiveStart(NOW.plusDays(1));
		var future = PointsMallItemServiceImpl.redemptionOption(item, coupon, 100, 0, NOW);
		assertEquals("尚未开始", future.couponBlocker());
		assertEquals(NOW.plusDays(1), future.receiveStart());
		assertFalse(future.redeemable());
	}

	@Test
	void receivingWindowIsInclusiveAtBothBoundaries() {
		Coupon coupon = coupon();
		var item = item(1L, 10);
		coupon.setReceiveStart(NOW);
		coupon.setReceiveEnd(NOW.plusHours(1));
		assertEquals("尚未开始",
				PointsMallItemServiceImpl.redemptionOption(item, coupon, 10, 0, NOW.minusNanos(1)).couponBlocker());
		assertTrue(PointsMallItemServiceImpl.redemptionOption(item, coupon, 10, 0, NOW).redeemable());
		assertTrue(PointsMallItemServiceImpl.redemptionOption(item, coupon, 10, 0, NOW.plusHours(1)).redeemable());
		assertEquals("已结束",
				PointsMallItemServiceImpl.redemptionOption(item, coupon, 10, 0, NOW.plusHours(1).plusNanos(1)).couponBlocker());
	}

	@Test
	void mallBatchesAccountCountsAndAgreesWithAssistantFacts() {
		Coupon limited = coupon();
		limited.setId(18L);
		limited.setName("十积分券");
		limited.setTotal(20);
		limited.setRemained(19);
		limited.setReceiveStart(null);
		limited.setReceiveEnd(null);
		Coupon expensive = coupon();
		expensive.setId(19L);
		expensive.setName("额外优惠券");
		expensive.setReceiveStart(null);
		expensive.setReceiveEnd(null);

		List<Long> countRequests = new ArrayList<>();
		var coupons = proxy(CouponService.class, (method, args) -> {
			assertEquals("listByIds", method);
			assertEquals(List.of(18L, 19L), args[0]);
			return List.of(limited, expensive);
		});
		var counts = proxy(CouponUserMapper.class, (method, args) -> {
			assertEquals("countByUserAndCoupons", method);
			assertEquals(List.of(18L, 19L), args[1]);
			long userId = (Long) args[0];
			countRequests.add(userId);
			return userId == 7L ? List.of(Map.of("coupon_id", 18L, "cnt", 1L)) : List.of();
		});
		var points = proxy(UserPointsService.class, (method, args) -> {
			assertEquals("lambdaQuery", method);
			return new LambdaQueryChainWrapper<UserPoints>((UserPointsMapper) null) {
				@Override
				public UserPoints one() {
					UserPoints account = new UserPoints();
					account.setTotalPoints(110);
					return account;
				}
			};
		});
		var items = proxy(PointsMallItemMapper.class, (method, args) -> {
			assertEquals("selectItemsWithCoupon", method);
			var cheapItem = item(1L, 10);
			cheapItem.setCouponId(18L);
			cheapItem.setRemained(19);
			var expensiveItem = item(2L, 120);
			expensiveItem.setCouponId(19L);
			return List.of(cheapItem, expensiveItem);
		});
		var mall = new PointsMallItemServiceImpl(coupons, counts, points, null);
		ReflectionTestUtils.setField(mall, "baseMapper", items);
		var claimed = mall.getUserMall(7L);
		var unclaimed = mall.getUserMall(8L);
		assertEquals(110, claimed.getTotalPoints());
		assertEquals(19, claimed.getItems().getFirst().getRemained());
		assertFalse(claimed.getItems().getFirst().getRedeemable());
		assertEquals("已达领取上限", claimed.getItems().getFirst().getRedemptionReason());
		assertTrue(unclaimed.getItems().getFirst().getRedeemable());
		assertEquals("积分不足", unclaimed.getItems().getLast().getRedemptionReason());

		var assistant = new AiPointsMallService(mall, null, null);
		var claimedAdvice = assistant.adviseFromFacts(7L, "十积分券");
		assertEquals(110, claimedAdvice.balance());
		assertEquals(claimed.getItems().getFirst().getRedemptionReason(),
				claimedAdvice.options().getFirst().couponBlocker());
		assertEquals(List.of(1L), assistant.adviseFromFacts(8L, null).options().stream()
				.map(PointsRedemptionVO.Option::itemId).toList());
		assertEquals(10, assistant.adviseFromFacts(8L, "额外优惠券").options().getFirst().missingPoints());
		assertEquals(List.of(7L, 8L, 7L, 8L, 8L), countRequests);
	}

	@Test
	void matchingReturnsOnlyServerComputedDetailsAndKeepsAccountFactsOutOfThePrompt() {
		var facts = facts();
		ChatClient model = ChatClient.create(prompt -> {
			String input = prompt.getUserMessage().getText();
			assertTrue(input.contains("十元满减券"));
			assertFalse(input.contains("missingPoints"));
			assertFalse(input.contains("72"));
			return reply("""
					{"mode":"MATCHED","numbers":[2,2,99],"missingPoints":999}
					""");
		});
		var service = new AiPointsMallService(mall(facts), model, new ObjectMapper());
		var answer = service.advise(8L, "我换十元满减券还差多少？");

		assertEquals(72, answer.balance());
		assertEquals(List.of(facts.options().get(1)), answer.options());
		assertEquals(28, answer.options().getFirst().missingPoints());
	}

	@Test
	void fallsBackToCurrentOptionsWhenAiFailsAndSupportsNamedLookup() {
		var facts = facts();
		var service = new AiPointsMallService(mall(facts), ChatClient.create(prompt -> reply("invalid")), new ObjectMapper());
		var overview = service.advise(8L, "能换啥");

		assertEquals(List.of(facts.options().getFirst()), overview.options());
		assertTrue(overview.notice().contains("暂时无法理解"));
		assertEquals(List.of(facts.options().get(1)), service.adviseFromFacts(8L, "十元满减券").options());
		assertTrue(service.adviseFromFacts(8L, "不存在的券").options().isEmpty());
	}

	private PointsRedemptionVO facts() {
		Coupon coupon = coupon();
		coupon.setName("五元无门槛券");
		var affordable = PointsMallItemServiceImpl.redemptionOption(item(10L, 50), coupon, 72, 0, NOW);
		coupon.setName("十元满减券");
		var insufficient = PointsMallItemServiceImpl.redemptionOption(item(20L, 100), coupon, 72, 0, NOW);
		return new PointsRedemptionVO(72, List.of(affordable, insufficient));
	}

	private Coupon coupon() {
		Coupon coupon = new Coupon();
		coupon.setStatus(1);
		coupon.setReceiveStart(NOW.minusDays(1));
		coupon.setReceiveEnd(NOW.plusDays(7));
		coupon.setPerLimit(1);
		coupon.setTotal(10);
		coupon.setRemained(5);
		return coupon;
	}

	private PointsMallItemVO item(Long id, int cost) {
		PointsMallItemVO item = new PointsMallItemVO();
		item.setId(id);
		item.setPointsCost(cost);
		return item;
	}

	private PointsMallItemService mall(PointsRedemptionVO facts) {
		return (PointsMallItemService) Proxy.newProxyInstance(PointsMallItemService.class.getClassLoader(),
				new Class<?>[]{PointsMallItemService.class}, (proxy, method, args) -> {
					assertEquals("getRedemptionOptions", method.getName());
					assertEquals(8L, args[0]);
					return facts;
				});
	}

	private ChatResponse reply(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}

	private static <T> T proxy(Class<T> type, BiFunction<String, Object[], Object> call) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
				(proxy, method, args) -> call.apply(method.getName(), args)));
	}
}
