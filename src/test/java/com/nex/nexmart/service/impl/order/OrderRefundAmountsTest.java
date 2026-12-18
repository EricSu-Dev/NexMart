package com.nex.nexmart.service.impl.order;

import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.order.Payment;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OrderRefundAmountsTest {
	@Test
	void allocatesOrderCouponAfterPromotionsAndProductCoupons() {
		OrderItem first = item(1L, "50.00");
		first.setQuantity(2);
		first.setPromotionalPrice(new BigDecimal("40.00"));
		first.setCouponDiscount(new BigDecimal("5.00"));
		OrderItem second = item(2L, "25.00");

		var limits = OrderRefundAmounts.limits(List.of(first, second), paid("90.00"));
		assertEquals(Map.of(1L, new BigDecimal("67.50"), 2L, new BigDecimal("22.50")), limits);
		assertDoesNotThrow(() -> OrderRefundAmounts.requireAmount(new BigDecimal("67.50"), limits.get(1L)));
		assertThrows(BusinessException.class,
				() -> OrderRefundAmounts.requireAmount(new BigDecimal("67.51"), limits.get(1L)));
		assertThrows(BusinessException.class,
				() -> OrderRefundAmounts.requireAmount(new BigDecimal("10.001"), limits.get(1L)));
	}

	@Test
	void assignsEveryCentRegardlessOfInputOrder() {
		OrderItem first = item(1L, "10.00");
		OrderItem second = item(2L, "10.00");
		OrderItem third = item(3L, "10.00");
		var limits = OrderRefundAmounts.limits(List.of(first, second, third), paid("20.00"));

		assertEquals(Map.of(1L, new BigDecimal("6.66"), 2L, new BigDecimal("6.67"),
				3L, new BigDecimal("6.67")), limits);
		assertEquals(limits, OrderRefundAmounts.limits(List.of(third, first, second), paid("20.00")));
	}

	@Test
	void usesSeckillPriceAndRespectsTheRemainingPayment() {
		OrderItem seckill = item(1L, "200.00");
		seckill.setSeckillPrice(new BigDecimal("49.90"));
		Payment payment = paid("49.90");
		assertEquals(Map.of(1L, new BigDecimal("49.90")), OrderRefundAmounts.limits(List.of(seckill), payment));

		payment.setRefundedAmount(new BigDecimal("20.00"));
		assertEquals(Map.of(1L, new BigDecimal("29.90")), OrderRefundAmounts.limits(List.of(seckill), payment));
		assertEquals(Map.of(), OrderRefundAmounts.limits(List.of(seckill), paid("0.00")));
		assertEquals(Map.of(), OrderRefundAmounts.limits(List.of(seckill), null));
	}

	@Test
	void selectsTheCurrentApplicationAfterWithdrawalAndReapplication() {
		ReturnOrder canceled = ReturnOrder.builder().id(1L).status(ReturnOrderStatusConstant.CANCELED).build();
		ReturnOrder newerCanceled = ReturnOrder.builder().id(2L).status(ReturnOrderStatusConstant.CANCELED).build();
		ReturnOrder reapplied = ReturnOrder.builder().id(3L).status(ReturnOrderStatusConstant.APPLYING).build();
		assertSame(newerCanceled, OrderServiceImpl.currentReturn(canceled, newerCanceled));
		assertSame(reapplied, OrderServiceImpl.currentReturn(reapplied, newerCanceled));
		assertSame(reapplied, OrderServiceImpl.currentReturn(canceled, reapplied));
	}

	private static OrderItem item(long id, String price) {
		OrderItem item = new OrderItem();
		item.setId(id);
		item.setPrice(new BigDecimal(price));
		item.setQuantity(1);
		return item;
	}

	private static Payment paid(String amount) {
		Payment payment = new Payment();
		payment.setAmount(new BigDecimal(amount));
		payment.setStatus(1);
		return payment;
	}
}
