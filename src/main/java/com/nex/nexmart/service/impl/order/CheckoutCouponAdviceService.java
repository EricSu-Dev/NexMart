package com.nex.nexmart.service.impl.order;

import com.nex.nexmart.model.dto.order.OrderPreviewDTO;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.vo.order.OrderPreviewVO;
import com.nex.nexmart.service.intf.coupon.CouponService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class CheckoutCouponAdviceService {
	private static final int DISPLAY_LIMIT = 3;
	private static final Comparator<Option> BEST_FIRST = Comparator
			.comparing((Option option) -> option.amounts().finalAmount())
			.thenComparing(Option::couponId)
			.thenComparing(Option::cartItemId, Comparator.nullsFirst(Comparator.naturalOrder()));

	private final CheckoutPricingService pricingService;
	private final CouponService couponService;

	@Transactional(readOnly = true)
	public Comparison compare(Long userId, OrderPreviewDTO dto) {
		CheckoutPricingService.Snapshot checkout = pricingService.loadForComparison(userId, dto.getCartItemIds());
		return compareSnapshot(checkout, dto.getOrderUserCouponId(), CheckoutPricingService.selectedProductCoupons(dto),
				couponService.getClaimableCenterCoupons(userId));
	}

	static Comparison compareSnapshot(CheckoutPricingService.Snapshot checkout, Long selectedOrderCoupon,
	                                  Map<Long, Long> selectedProducts, List<Coupon> claimableCoupons) {
		OrderPreviewVO preview = checkout.preview(selectedOrderCoupon, selectedProducts);
		Amounts current = amounts(preview);
		Map<Long, BigDecimal> currentDiscounts = preview.getProductCouponDiscountMap();
		Amounts withoutCoupons = amounts(checkout.price(null, Map.of()));

		Option bestOwned = bestOwnedAlternative(checkout, selectedOrderCoupon, selectedProducts, currentDiscounts,
				current.finalAmount());
		BigDecimal alreadyAvailable = bestOwned == null ? current.finalAmount() : bestOwned.amounts().finalAmount();
		List<Option> claimable = claimableCoupons.stream()
				.filter(coupon -> coupon.getValidDays() != null && coupon.getValidDays() > 0)
				.map(coupon -> bestProductAlternative(checkout, coupon, null, selectedOrderCoupon, selectedProducts,
						currentDiscounts, current.finalAmount(), alreadyAvailable))
				.filter(Objects::nonNull).sorted(BEST_FIRST).limit(DISPLAY_LIMIT).toList();
		int unappliedProducts = selectedProducts.size() - currentDiscounts.size();
		return new Comparison(current, withoutCoupons, bestOwned, claimable, unappliedProducts);
	}

	private static Option bestOwnedAlternative(CheckoutPricingService.Snapshot checkout, Long orderCouponId,
	                                            Map<Long, Long> selectedProducts, Map<Long, BigDecimal> currentDiscounts,
	                                            BigDecimal currentAmount) {
		List<Option> options = new ArrayList<>();
		for (var entry : checkout.heldCoupons().entrySet()) {
			Long userCouponId = entry.getKey();
			Coupon coupon = entry.getValue();
			Option option;
			if (Integer.valueOf(2).equals(coupon.getCouponType())) {
				OrderPreviewVO trial = checkout.price(userCouponId, currentDiscounts);
				option = Boolean.TRUE.equals(trial.getOrderCouponUsable())
						? cheaperOption(coupon, null, null, trial, currentAmount, currentAmount, null) : null;
			} else {
				option = bestProductAlternative(checkout, coupon, userCouponId, orderCouponId, selectedProducts,
						currentDiscounts, currentAmount, currentAmount);
			}
			if (option != null) options.add(option);
		}
		return options.stream().min(BEST_FIRST).orElse(null);
	}

	private static Option bestProductAlternative(CheckoutPricingService.Snapshot checkout, Coupon coupon,
	                                             Long userCouponId, Long orderCouponId, Map<Long, Long> selectedProducts,
	                                             Map<Long, BigDecimal> currentDiscounts, BigDecimal currentAmount,
	                                             BigDecimal alreadyAvailable) {
		if (userCouponId != null && selectedProducts.entrySet().stream()
				.anyMatch(entry -> userCouponId.equals(entry.getValue()) && currentDiscounts.containsKey(entry.getKey()))) return null;

		List<Option> options = new ArrayList<>();
		for (var item : checkout.cartProducts().entrySet()) {
			Product product = item.getValue();
			BigDecimal discount = checkout.cappedProductDiscount(item.getKey(), coupon);
			if (discount == null || discount.compareTo(currentDiscounts.getOrDefault(item.getKey(), BigDecimal.ZERO)) <= 0) continue;
			Map<Long, BigDecimal> proposed = new HashMap<>(currentDiscounts);
			proposed.put(item.getKey(), discount);
			OrderPreviewVO trial = checkout.price(orderCouponId, proposed);
			Option option = cheaperOption(coupon, item.getKey(), product.getName(), trial, currentAmount, alreadyAvailable,
					userCouponId == null ? coupon.getReceiveEnd() : null);
			if (option != null) options.add(option);
		}
		return options.stream().min(BEST_FIRST).orElse(null);
	}

	private static Option cheaperOption(Coupon coupon, Long cartItemId, String productName, OrderPreviewVO trial,
	                                    BigDecimal currentAmount, BigDecimal alreadyAvailable, LocalDateTime receiveEnd) {
		if (trial.getFinalAmount().signum() <= 0 || trial.getFinalAmount().compareTo(alreadyAvailable) >= 0) return null;
		return new Option(coupon.getId(), coupon.getName(), cartItemId, productName, terms(coupon), amounts(trial),
				currentAmount.subtract(trial.getFinalAmount()), alreadyAvailable.subtract(trial.getFinalAmount()), receiveEnd);
	}

	private static String terms(Coupon coupon) {
		return switch (coupon.getDiscountType()) {
			case 1 -> "单件标价满" + coupon.getMinAmount().toPlainString() + "元减" + coupon.getDiscountAmount().toPlainString() + "元";
			case 2 -> coupon.getDiscountRate().movePointRight(1).stripTrailingZeros().toPlainString() + "折";
			case 3 -> "无门槛减" + coupon.getDiscountAmount().toPlainString() + "元";
			default -> "";
		};
	}

	private static Amounts amounts(OrderPreviewVO preview) {
		return new Amounts(preview.getFinalAmount(), preview.getPromotionTotalDiscount(),
				preview.getProductCouponTotalDiscount(), Objects.requireNonNullElse(preview.getOrderCouponDiscount(), BigDecimal.ZERO),
				preview.getOrderCouponUsableReason());
	}

	public record Comparison(Amounts current, Amounts withoutCoupons, Option bestOwned,
	                         List<Option> claimableOptions, int unappliedProductCoupons) {}
	public record Amounts(BigDecimal finalAmount, BigDecimal promotionDiscount, BigDecimal productCouponDiscount,
	                      BigDecimal orderCouponDiscount, String orderCouponReason) {}
	public record Option(Long couponId, String couponName, Long cartItemId, String productName, String terms, Amounts amounts,
						 BigDecimal savingsFromCurrent, BigDecimal savingsFromBestOwned, LocalDateTime receiveEnd) {}
}
