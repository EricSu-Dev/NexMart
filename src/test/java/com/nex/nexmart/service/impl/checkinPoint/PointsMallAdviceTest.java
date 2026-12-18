package com.nex.nexmart.service.impl.checkinPoint;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.vo.checkinPoint.PointsMallItemVO;
import com.nex.nexmart.model.vo.checkinPoint.PointsRedemptionVO;
import com.nex.nexmart.service.ai.AiPointsMallService;
import com.nex.nexmart.service.intf.PointsMallItemService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.List;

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
		assertEquals("已达到该券领取上限",
				PointsMallItemServiceImpl.redemptionOption(item, coupon, 100, 1, NOW).couponBlocker());

		coupon.setRemained(0);
		assertEquals("券已被领完",
				PointsMallItemServiceImpl.redemptionOption(item, coupon, 100, 0, NOW).couponBlocker());

		coupon.setRemained(5);
		coupon.setReceiveStart(NOW.plusDays(1));
		var future = PointsMallItemServiceImpl.redemptionOption(item, coupon, 100, 0, NOW);
		assertEquals("尚未开始兑换", future.couponBlocker());
		assertEquals(NOW.plusDays(1), future.receiveStart());
		assertFalse(future.redeemable());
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
		var answer = service.advise(8L, null, "我换十元满减券还差多少？");

		assertEquals(72, answer.balance());
		assertEquals(List.of(facts.options().get(1)), answer.options());
		assertEquals(28, answer.options().getFirst().missingPoints());
	}

	@Test
	void fallsBackToCurrentOptionsWhenAiFailsAndSupportsDirectLookup() {
		var facts = facts();
		var service = new AiPointsMallService(mall(facts), ChatClient.create(prompt -> reply("invalid")), new ObjectMapper());
		var overview = service.advise(8L, null, "能换啥");

		assertEquals(List.of(facts.options().getFirst()), overview.options());
		assertTrue(overview.notice().contains("暂时无法理解"));
		assertEquals(List.of(facts.options().get(1)), service.advise(8L, 20L, null).options());
		assertTrue(service.advise(8L, 99L, null).options().isEmpty());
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
}
