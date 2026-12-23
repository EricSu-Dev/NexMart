package com.nex.nexmart.service.impl.order;

import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.service.impl.order.CheckoutCouponClaimService.ClaimableOrderCoupons;
import com.nex.nexmart.service.impl.order.CheckoutCouponClaimService.PointsCoupon;
import com.nex.nexmart.service.impl.order.CheckoutCouponClaimService.SeckillCoupon;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheckoutCouponAdviceSingleItemTest {
	@Test
	void combinesOwnedProductAndOrderCoupons() {
		Product product = product(11L, 1L, "39.80");
		Coupon productCoupon = coupon(1L, 1, 3, "5.00");
		Coupon orderCoupon = coupon(2L, 2, 3, "5.00");
		var checkout = snapshot(product, Map.of(101L, productCoupon, 102L, orderCoupon), "0");

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(), List.of(),
				ClaimableOrderCoupons.empty());

		money("39.80", result.current().finalAmount());
		assertNotNull(result.bestOwned());
		money("29.80", result.bestOwned().amounts().finalAmount());
		assertEquals("券 1", result.bestOwned().productCoupon().couponName());
		assertEquals("券 2", result.bestOwned().orderCoupon().couponName());
		assertEquals(101L, result.bestOwned().productCoupon().userCouponId());
		assertEquals(102L, result.bestOwned().orderCoupon().userCouponId());
		money("10.00", result.bestOwned().savingsFromCurrent());
		assertFalse(result.bestOwned().sameAsCurrent());
	}

	@Test
	void marksBestOwnedPlanAsCurrentWhenAlreadySelected() {
		Product product = product(11L, 1L, "39.80");
		Coupon productCoupon = coupon(1L, 1, 3, "5.00");
		Coupon orderCoupon = coupon(2L, 2, 3, "5.00");
		var checkout = snapshot(product, Map.of(101L, productCoupon, 102L, orderCoupon), "0");

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, 102L, Map.of(21L, 101L), List.of(),
				ClaimableOrderCoupons.empty());

		money("29.80", result.current().finalAmount());
		assertNotNull(result.bestOwned());
		money("29.80", result.bestOwned().amounts().finalAmount());
		assertTrue(result.bestOwned().sameAsCurrent());
		money("0.00", result.bestOwned().savingsFromCurrent());
	}

	@Test
	void keepsTenYuanClaimableWhenFiveYuanProductCouponIsOnlySelected() {
		Product product = product(11L, 1L, "39.80");
		Coupon fiveProduct = coupon(1L, 1, 3, "5.00");
		Coupon fiveOrder = coupon(2L, 2, 3, "5.00");
		Coupon tenProduct = coupon(3L, 1, 3, "10.00");
		var checkout = snapshot(product, Map.of(101L, fiveProduct, 102L, fiveOrder), "0");

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(21L, 101L),
				List.of(tenProduct), ClaimableOrderCoupons.empty());

		money("34.80", result.current().finalAmount());
		money("29.80", result.bestOwned().amounts().finalAmount());
		assertEquals(1, result.claimableOptions().size());
		var option = result.claimableOptions().getFirst();
		assertEquals(3L, option.couponId());
		money("24.80", option.amounts().finalAmount());
		money("10.00", option.savingsFromCurrent());
		money("5.00", option.savingsFromBestOwned());
		assertEquals("券 3", option.productCoupon().couponName());
		assertEquals("券 2", option.orderCoupon().couponName());
	}

	@Test
	void prefersSingleProductThenCategoryThenStorewideOnEqualProductDiscount() {
		Product product = product(11L, 1L, "100.00");
		Coupon storewide = coupon(1L, 1, 3, "5.00");
		storewide.setScope(1);
		Coupon category = coupon(2L, 1, 3, "5.00");
		category.setScope(2);
		category.setScopeId(1L);
		Coupon single = coupon(3L, 1, 3, "5.00");
		single.setScope(3);
		single.setScopeId(11L);
		var checkout = snapshot(product, Map.of(101L, storewide, 102L, category, 103L, single), "0");

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(), List.of(),
				ClaimableOrderCoupons.empty());

		assertNotNull(result.bestOwned());
		assertEquals("券 3", result.bestOwned().productCoupon().couponName());
		assertEquals(3, result.bestOwned().productCoupon().scope());
		money("95.00", result.bestOwned().amounts().finalAmount());
	}

	@Test
	void recommendsClaimableSeckillAndPointsOrderCouponsStackedWithOwnedProductCoupon() {
		Product product = product(11L, 1L, "40.00");
		Coupon ownedProduct = coupon(1L, 1, 3, "5.00");
		Coupon seckillOrder = coupon(2L, 2, 3, "5.00");
		Coupon pointsOrder = coupon(3L, 2, 3, "3.00");
		var checkout = snapshot(product, Map.of(101L, ownedProduct), "0");
		var claimableOrders = new ClaimableOrderCoupons(
				List.of(new SeckillCoupon(seckillOrder, 88L, "午间秒杀", 888L)),
				List.of(new PointsCoupon(pointsOrder, 66L, 500)));

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(21L, 101L), List.of(),
				claimableOrders);

		money("35.00", result.bestOwned().amounts().finalAmount());
		assertEquals(1, result.seckillOptions().size());
		var seckill = result.seckillOptions().getFirst();
		assertEquals("SECKILL", seckill.source());
		assertEquals(88L, seckill.activityId());
		assertEquals(888L, seckill.seckillItemId());
		assertEquals("券 1", seckill.productCoupon().couponName());
		assertEquals("券 2", seckill.orderCoupon().couponName());
		money("30.00", seckill.amounts().finalAmount());

		assertEquals(1, result.pointsOptions().size());
		var points = result.pointsOptions().getFirst();
		assertEquals("POINTS", points.source());
		assertEquals(66L, points.pointsMallItemId());
		assertEquals(500, points.pointsCost());
		money("32.00", points.amounts().finalAmount());
	}

	@Test
	void doesNotRecommendOrderCouponsWhenPromotionBlocksThem() {
		Product product = product(11L, 1L, "40.00");
		Coupon ownedProduct = coupon(1L, 1, 3, "5.00");
		Coupon seckillOrder = coupon(2L, 2, 3, "5.00");
		var checkout = snapshot(product, Map.of(101L, ownedProduct), "2.00");
		var claimableOrders = new ClaimableOrderCoupons(
				List.of(new SeckillCoupon(seckillOrder, 88L, "午间秒杀", 888L)), List.of());

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(), List.of(),
				claimableOrders);

		money("33.00", result.bestOwned().amounts().finalAmount());
		assertTrue(result.seckillOptions().isEmpty());
		assertTrue(result.pointsOptions().isEmpty());
	}

	@Test
	void recommendsOnlyCheapestClaimableProductCouponsAndKeepsTies() {
		Product product = product(11L, 1L, "100.00");
		Coupon tenA = coupon(1L, 1, 3, "10.00");
		Coupon five = coupon(2L, 1, 3, "5.00");
		Coupon tenB = coupon(3L, 1, 3, "10.00");
		var checkout = snapshot(product, Map.of(), "0");

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(),
				List.of(tenA, five, tenB), ClaimableOrderCoupons.empty());

		assertEquals(2, result.claimableOptions().size());
		assertEquals(1L, result.claimableOptions().get(0).couponId());
		assertEquals(3L, result.claimableOptions().get(1).couponId());
		result.claimableOptions().forEach(option -> money("90.00", option.amounts().finalAmount()));
	}

	@Test
	void recommendsOnlyCheapestSeckillAndPointsCouponsAndKeepsTies() {
		Product product = product(11L, 1L, "100.00");
		Coupon ownedProduct = coupon(1L, 1, 3, "5.00");
		Coupon seckillTenA = coupon(21L, 2, 3, "10.00");
		Coupon seckillFive = coupon(22L, 2, 3, "5.00");
		Coupon seckillTenB = coupon(23L, 2, 3, "10.00");
		Coupon pointsEightA = coupon(31L, 2, 3, "8.00");
		Coupon pointsThree = coupon(32L, 2, 3, "3.00");
		Coupon pointsEightB = coupon(33L, 2, 3, "8.00");
		var checkout = snapshot(product, Map.of(101L, ownedProduct), "0");
		var claimableOrders = new ClaimableOrderCoupons(
				List.of(new SeckillCoupon(seckillTenA, 88L, "午间秒杀", 881L),
						new SeckillCoupon(seckillFive, 88L, "午间秒杀", 882L),
						new SeckillCoupon(seckillTenB, 89L, "晚间秒杀", 883L)),
				List.of(new PointsCoupon(pointsEightA, 661L, 500),
						new PointsCoupon(pointsThree, 662L, 300),
						new PointsCoupon(pointsEightB, 663L, 600)));

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(21L, 101L), List.of(),
				claimableOrders);

		assertEquals(2, result.seckillOptions().size());
		assertEquals(List.of(21L, 23L), result.seckillOptions().stream().map(option -> option.couponId()).toList());
		result.seckillOptions().forEach(option -> money("85.00", option.amounts().finalAmount()));

		assertEquals(2, result.pointsOptions().size());
		assertEquals(List.of(31L, 33L), result.pointsOptions().stream().map(option -> option.couponId()).toList());
		result.pointsOptions().forEach(option -> money("87.00", option.amounts().finalAmount()));
	}

	private CheckoutPricingService.Snapshot snapshot(Product product, Map<Long, Coupon> coupons, String promotion) {
		return new CheckoutPricingService.Snapshot(Map.of(21L, product), coupons,
				product.getPrice(), new BigDecimal(promotion));
	}

	private Product product(Long id, Long categoryId, String unitPrice) {
		Product product = new Product();
		product.setId(id);
		product.setCategoryId(categoryId);
		product.setPrice(new BigDecimal(unitPrice));
		product.setName("测试商品");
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

	private void money(String expected, BigDecimal actual) {
		assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> "Expected " + expected + ", received " + actual);
	}
}