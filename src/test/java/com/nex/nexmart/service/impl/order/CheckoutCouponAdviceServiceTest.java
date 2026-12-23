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
		assertEquals(2, recommendation.productCoupons().size());
		assertEquals(4L, recommendation.productCoupons().stream()
				.filter(use -> Long.valueOf(21L).equals(use.cartItemId()))
				.findFirst().orElseThrow().couponId());
		assertEquals(2L, recommendation.productCoupons().stream()
				.filter(use -> Long.valueOf(22L).equals(use.cartItemId()))
				.findFirst().orElseThrow().couponId());
		assertMoney("162.00", recommendation.amounts().finalAmount());
		assertMoney("54.00", recommendation.savingsFromCurrent());
		assertMoney("36.00", recommendation.savingsFromBestOwned());
	}

	@Test
	void assignsOwnedProductCouponsGloballyAcrossItems() {
		Product itemA = product(11L, 1L, "50");
		Product itemB = product(12L, 1L, "50");
		Coupon storewide = coupon(1L, 1, 3, "30");
		Coupon itemAOnly = coupon(2L, 1, 3, "25");
		itemAOnly.setScope(3);
		itemAOnly.setScopeId(11L);
		var snapshot = new CheckoutPricingService.Snapshot(
				Map.of(21L, itemA, 22L, itemB),
				Map.of(101L, storewide, 102L, itemAOnly),
				new BigDecimal("100.00"), BigDecimal.ZERO);

		var result = CheckoutCouponAdviceService.compareSnapshot(snapshot, null, Map.of(), List.of());

		assertMoney("45.00", result.bestOwned().amounts().finalAmount());
		assertEquals(2, result.bestOwned().productCoupons().size());
		assertEquals(2L, result.bestOwned().productCoupons().stream()
				.filter(use -> Long.valueOf(21L).equals(use.cartItemId()))
				.findFirst().orElseThrow().couponId());
		assertEquals(1L, result.bestOwned().productCoupons().stream()
				.filter(use -> Long.valueOf(22L).equals(use.cartItemId()))
				.findFirst().orElseThrow().couponId());
	}

	@Test
	void recommendsAllClaimableCouponsThatUpgradeOwnedOrCoverUncoveredItems() {
		var items = new java.util.LinkedHashMap<Long, Product>();
		for (int i = 0; i < 5; i++) {
			items.put(21L + i, product(11L + i, 1L, "100"));
		}
		var owned = new java.util.LinkedHashMap<Long, Coupon>();
		owned.put(101L, coupon(1L, 1, 3, "10"));
		owned.put(102L, coupon(2L, 1, 3, "10"));
		var checkout = new CheckoutPricingService.Snapshot(items, owned, new BigDecimal("500.00"), BigDecimal.ZERO);
		List<Coupon> claimables = List.of(coupon(3L, 1, 3, "20"), coupon(4L, 1, 3, "19"),
				coupon(5L, 1, 3, "18"), coupon(6L, 1, 3, "17"));

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(), claimables);

		assertMoney("480.00", result.bestOwned().amounts().finalAmount());
		assertEquals(4, result.claimableOptions().size());
		assertEquals(java.util.Set.of(3L, 4L, 5L, 6L), result.claimableOptions().stream()
				.map(CheckoutCouponAdviceService.Option::couponId)
				.collect(java.util.stream.Collectors.toSet()));
		for (var option : result.claimableOptions()) {
			assertMoney("416.00", option.amounts().finalAmount());
			assertMoney("84.00", option.savingsFromCurrent());
			assertMoney("64.00", option.savingsFromBestOwned());
			assertEquals(5, option.productCoupons().size());
		}
	}

	@Test
	void marksUpgradeReplacementAndReassignsDisplacedOwnedCoupon() {
		Product itemA = product(11L, 1L, "100");
		Product itemB = product(12L, 1L, "100");
		Product itemC = product(13L, 1L, "100");
		var checkout = new CheckoutPricingService.Snapshot(
				Map.of(21L, itemA, 22L, itemB, 23L, itemC),
				Map.of(101L, coupon(1L, 1, 3, "5")),
				new BigDecimal("300.00"), BigDecimal.ZERO);
		Coupon ten = coupon(86L, 1, 3, "10");
		Coupon five = coupon(32L, 1, 3, "5");

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(),
				List.of(ten, five));

		assertEquals(2, result.claimableOptions().size());
		var upgrade = result.claimableOptions().stream()
				.filter(option -> Long.valueOf(86L).equals(option.couponId()))
				.findFirst().orElseThrow();
		var added = result.claimableOptions().stream()
				.filter(option -> Long.valueOf(32L).equals(option.couponId()))
				.findFirst().orElseThrow();
		assertEquals(1L, upgrade.upgradeFrom().couponId());
		assertNull(added.upgradeFrom());
		assertMoney("280.00", upgrade.amounts().finalAmount());
		assertEquals(3, upgrade.productCoupons().size());
	}

	@Test
	void recommendsOneClaimableCouponForEveryItemIncludingUncoveredItems() {
		var items = new java.util.LinkedHashMap<Long, Product>();
		for (int i = 0; i < 5; i++) {
			items.put(21L + i, product(11L + i, 1L, "100"));
		}
		var owned = new java.util.LinkedHashMap<Long, Coupon>();
		owned.put(101L, coupon(1L, 1, 3, "5"));
		owned.put(102L, coupon(2L, 1, 3, "4.99"));
		owned.put(103L, coupon(3L, 1, 3, "2"));
		var checkout = new CheckoutPricingService.Snapshot(items, owned, new BigDecimal("500.00"), BigDecimal.ZERO);
		List<Coupon> claimables = List.of(coupon(86L, 1, 3, "10"), coupon(32L, 1, 3, "5"),
				coupon(33L, 1, 3, "4.99"), coupon(37L, 1, 3, "5"), coupon(39L, 1, 3, "3.99"));

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(), claimables);

		assertEquals(5, result.claimableOptions().size());
		assertEquals(java.util.Set.of(21L, 22L, 23L, 24L, 25L), result.claimableOptions().stream()
				.map(CheckoutCouponAdviceService.Option::cartItemId)
				.collect(java.util.stream.Collectors.toSet()));
		for (var option : result.claimableOptions()) {
			assertMoney("471.02", option.amounts().finalAmount());
			assertEquals(5, option.productCoupons().size());
			assertEquals(5, option.productCoupons().stream().filter(use -> use.userCouponId() == null).count());
		}
	}

	@Test
	void canRecommendAnotherCopyOfAnOwnedProductCouponWithinPerLimit() {
		var items = new java.util.LinkedHashMap<Long, Product>();
		for (int i = 0; i < 3; i++) {
			items.put(21L + i, product(11L + i, 1L, "100"));
		}
		var owned = new java.util.LinkedHashMap<Long, Coupon>();
		Coupon five = coupon(32L, 1, 3, "5");
		owned.put(101L, five);
		var checkout = new CheckoutPricingService.Snapshot(items, owned, new BigDecimal("300.00"), BigDecimal.ZERO);
		Coupon fiveAgain = coupon(32L, 1, 3, "5");
		Coupon fourNinetyNine = coupon(33L, 1, 3, "4.99");

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(), List.of(),
				new CheckoutCouponClaimService.ClaimableOrderCoupons(List.of(), List.of()));

		assertEquals(1, result.bestOwned().productCoupons().size());

		var advice = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(),
				List.of(fiveAgain, fourNinetyNine));
		assertEquals(2, advice.claimableOptions().size());
		for (var option : advice.claimableOptions()) {
			assertMoney("285.01", option.amounts().finalAmount());
			assertEquals(3, option.productCoupons().size());
			assertEquals(1, option.productCoupons().stream().filter(use -> use.userCouponId() != null).count());
			assertEquals(2, option.productCoupons().stream().filter(use -> use.userCouponId() == null).count());
		}
	}

	@Test
	void multiItemRecommendsAllCheapestSeckillAndPointsOrderCoupons() {
		var checkout = new CheckoutPricingService.Snapshot(
				Map.of(21L, product(11L, 1L, "100"), 22L, product(12L, 2L, "100")),
				Map.of(101L, coupon(1L, 1, 3, "20"), 102L, coupon(2L, 1, 3, "10")),
				new BigDecimal("200.00"), BigDecimal.ZERO);
		Coupon seckillOne = coupon(41L, 2, 3, "30");
		Coupon seckillTwo = coupon(42L, 2, 3, "30");
		Coupon pointsOne = coupon(51L, 2, 3, "30");
		Coupon pointsTwo = coupon(52L, 2, 3, "30");
		var claimableOrderCoupons = new CheckoutCouponClaimService.ClaimableOrderCoupons(
				List.of(new CheckoutCouponClaimService.SeckillCoupon(seckillOne, 701L, "秒杀一", 801L),
						new CheckoutCouponClaimService.SeckillCoupon(seckillTwo, 702L, "秒杀二", 802L)),
				List.of(new CheckoutCouponClaimService.PointsCoupon(pointsOne, 901L, 300),
						new CheckoutCouponClaimService.PointsCoupon(pointsTwo, 902L, 300)));

		var result = CheckoutCouponAdviceService.compareSnapshot(checkout, null, Map.of(), List.of(),
				claimableOrderCoupons);

		assertMoney("170.00", result.bestOwned().amounts().finalAmount());
		assertEquals(2, result.bestOwned().productCoupons().size());
		assertEquals(2, result.seckillOptions().size());
		assertEquals(2, result.pointsOptions().size());
		for (var option : result.seckillOptions()) {
			assertMoney("140.00", option.amounts().finalAmount());
			assertMoney("60.00", option.savingsFromCurrent());
			assertMoney("30.00", option.savingsFromBestOwned());
			assertEquals(2, option.productCoupons().size());
		}
		for (var option : result.pointsOptions()) {
			assertMoney("140.00", option.amounts().finalAmount());
			assertEquals(2, option.productCoupons().size());
		}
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
