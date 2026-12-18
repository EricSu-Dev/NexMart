package com.nex.nexmart.service.impl.order;

import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.product.Product;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CheckoutCouponAdviceServiceTest {
	@Test
	void capsProductCouponToTheDiscountedLineAndSkipsZeroPaymentAdvice() {
		var product = new com.nex.nexmart.model.entity.product.Product();
		product.setId(10L);
		product.setPrice(new java.math.BigDecimal("100"));
		var coupon = new com.nex.nexmart.model.entity.coupon.Coupon();
		coupon.setId(12L);
		coupon.setCouponType(1);
		coupon.setScope(3);
		coupon.setScopeId(10L);
		coupon.setDiscountType(3);
		coupon.setDiscountAmount(new java.math.BigDecimal("80"));
		var other = new com.nex.nexmart.model.entity.product.Product();
		other.setId(11L);
		other.setPrice(new java.math.BigDecimal("100"));
		var snapshot = new CheckoutPricingService.Snapshot(java.util.Map.of(1L, product, 2L, other),
				java.util.Map.of(9L, coupon), new java.math.BigDecimal("200"), new java.math.BigDecimal("40"),
				java.util.Map.of(1L, new java.math.BigDecimal("60"), 2L, new java.math.BigDecimal("100")));
		assertMoney("100", snapshot.preview(null, java.util.Map.of(1L, 9L)).getFinalAmount());
		var advice = CheckoutCouponAdviceService.compareSnapshot(snapshot, null, java.util.Map.of(), java.util.List.of());
		assertMoney("100", advice.bestOwned().amounts().finalAmount());
	}
	@Test
	void ranksClaimableAndOwnedCouponsUsingTheSameOrderDiscount() {
		Coupon orderCoupon = coupon(3L, 2, 2, "0");
		orderCoupon.setDiscountRate(new BigDecimal("0.90"));
		var checkout = snapshot(Map.of(101L, coupon(1L, 1, 3, "10"),
				102L, coupon(2L, 1, 3, "20"), 103L, orderCoupon), "0");
		Coupon better = coupon(4L, 1, 3, "50");
		better.setScope(3);
		better.setScopeId(11L);
		Coupon weakerThanOwned = coupon(5L, 1, 3, "15");
		weakerThanOwned.setScope(3);
		weakerThanOwned.setScopeId(11L);
		Coupon categoryMismatch = coupon(6L, 1, 3, "80");
		categoryMismatch.setScope(2);
		categoryMismatch.setScopeId(99L);
		Coupon thresholdNotMet = coupon(7L, 1, 1, "80");
		thresholdNotMet.setScope(2);
		thresholdNotMet.setScopeId(1L);
		thresholdNotMet.setMinAmount(new BigDecimal("110"));
		Coupon expiresOnClaim = coupon(8L, 1, 3, "90");
		expiresOnClaim.setValidDays(0);

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, 103L, Map.of(21L, 101L),
				List.of(better, weakerThanOwned, categoryMismatch, thresholdNotMet, expiresOnClaim));
		assertMoney("216.00", result.current().finalAmount());
		assertMoney("250.00", result.withoutCoupons().finalAmount());
		assertMoney("198.00", result.bestOwned().amounts().finalAmount());
		assertEquals(1, result.claimableOptions().size());
		var recommendation = result.claimableOptions().getFirst();
		assertEquals(4L, recommendation.couponId());
		assertEquals(21L, recommendation.cartItemId());
		assertMoney("180.00", recommendation.amounts().finalAmount());
		assertMoney("36.00", recommendation.savingsFromCurrent());
		assertMoney("18.00", recommendation.savingsFromBestOwned());
	}

	@Test
	void keepsPromotionsAndExplainsBlockedOrderCoupon() {
		var checkout = snapshot(Map.of(101L, coupon(1L, 2, 3, "40")), "30");
		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, 101L, Map.of(21L, 999L),
				List.of(coupon(2L, 1, 3, "15")));
		assertMoney("220.00", result.current().finalAmount());
		assertMoney("220.00", result.withoutCoupons().finalAmount());
		assertEquals("此订单券不能与该订单的促销活动叠加使用", result.current().orderCouponReason());
		assertEquals(1, result.unappliedProductCoupons());
		assertNull(result.bestOwned());
		assertMoney("205.00", result.claimableOptions().getFirst().amounts().finalAmount());
	}

	@Test
	void previewRejectsReuseAndDoesNotApplyACouponOutsideTheOwnedSet() {
		var checkout = snapshot(Map.of(101L, coupon(1L, 1, 3, "10")), "0");
		assertThrows(BusinessException.class, () -> checkout.preview(null, Map.of(21L, 101L, 22L, 101L)));
		var preview = checkout.preview(999L, Map.of(21L, 999L));
		assertFalse(preview.getOrderCouponUsable());
		assertMoney("250.00", preview.getFinalAmount());
	}

	private CheckoutPricingService.Snapshot snapshot(Map<Long, Coupon> coupons, String promotion) {
		return new CheckoutPricingService.Snapshot(Map.of(21L, product(11L, 1L, "100"),
				22L, product(12L, 2L, "150")), coupons, new BigDecimal("250.00"), new BigDecimal(promotion));
	}

	private Product product(Long id, Long categoryId, String unitPrice) {
		Product product = new Product();
		product.setId(id);
		product.setCategoryId(categoryId);
		product.setPrice(new BigDecimal(unitPrice));
		product.setName("商品 " + id);
		return product;
	}

	private Coupon coupon(Long id, int type, int discountType, String discount) {
		Coupon coupon = new Coupon();
		coupon.setId(id);
		coupon.setName("券 " + id);
		coupon.setCouponType(type);
		coupon.setDiscountType(discountType);
		coupon.setDiscountAmount(new BigDecimal(discount));
		coupon.setScope(1);
		coupon.setValidDays(3);
		return coupon;
	}

	private void assertMoney(String expected, BigDecimal actual) {
		assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> "Expected " + expected + ", received " + actual);
	}
}
