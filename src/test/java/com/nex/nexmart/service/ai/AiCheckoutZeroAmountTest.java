package com.nex.nexmart.service.ai;

import com.nex.nexmart.model.dto.order.OrderPreviewDTO;
import com.nex.nexmart.service.impl.order.CheckoutCouponAdviceService;
import com.nex.nexmart.service.impl.order.CheckoutCouponAdviceService.Amounts;
import com.nex.nexmart.service.impl.order.CheckoutCouponAdviceService.Comparison;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AiCheckoutZeroAmountTest {
	@Test
	void zeroPaymentUsesVerifiedAmountsAndSkipsModel() {
		var calls = new AtomicInteger();
		for (String withoutCoupons : List.of("100.00", "0.00")) {
			var comparison = comparison("0.00", withoutCoupons);
			var service = service(comparison, calls);
			var result = service.analyze(7L, new OrderPreviewDTO());
			assertSame(comparison, result.comparison());
			assertTrue(result.explanation().contains("暂不支持零元订单"));
			assertTrue(result.explanation().contains(withoutCoupons.equals("0.00") ? "调整商品或核对促销" : "取消部分优惠券"));
		}
		assertEquals(0, calls.get());
	}

	@Test
	void positivePaymentStillCallsModel() {
		var calls = new AtomicInteger();
		var result = service(comparison("0.01", "100.00"), calls).analyze(7L, new OrderPreviewDTO());
		assertEquals("正常试算", result.explanation());
		assertEquals(1, calls.get());
	}

	private AiCheckoutCouponService service(Comparison comparison, AtomicInteger calls) {
		var advice = new CheckoutCouponAdviceService(null, null, null) {
			@Override public Comparison compare(Long userId, OrderPreviewDTO request) { return comparison; }
		};
		var client = ChatClient.create(prompt -> {
			calls.incrementAndGet();
			return new ChatResponse(List.of(new Generation(new AssistantMessage("正常试算"))));
		});
		return new AiCheckoutCouponService(advice, client);
	}

	private Comparison comparison(String current, String without) {
		return new Comparison(amounts(current), amounts(without), null, List.of(), 0);
	}

	private Amounts amounts(String value) {
		return new Amounts(new BigDecimal(value), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, null);
	}
}
