package com.nex.nexmart.service.impl.order;

import com.nex.nexmart.model.dto.order.OrderPreviewDTO;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.vo.order.OrderPreviewVO;
import com.nex.nexmart.service.impl.order.CheckoutCouponClaimService.ClaimableOrderCoupons;
import com.nex.nexmart.service.impl.order.CheckoutCouponClaimService.PointsCoupon;
import com.nex.nexmart.service.impl.order.CheckoutCouponClaimService.SeckillCoupon;
import com.nex.nexmart.service.intf.coupon.CouponService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class CheckoutCouponAdviceService {
	private static final BigDecimal ZERO = BigDecimal.ZERO;
	/** 多商品领券中心按商品逐个给可领券推荐，优先于微小金额差异。 */
	private static final long CLAIMABLE_MATCH_PRIORITY = 100_000_000_000_000L;

	/** 单商品已领券最优组合：应付最低 → 同价优先商品券 → 商品券让利更高 → 单商品 > 分类 > 全场 → 稳定排序。 */
	private static final Comparator<SinglePlan> SINGLE_PLAN_ORDER = Comparator
			.comparing((SinglePlan plan) -> plan.amounts().finalAmount())
			.thenComparing(plan -> plan.product() != null ? 0 : 1)
			.thenComparing(plan -> plan.product() == null ? ZERO : plan.product().discount(), Comparator.reverseOrder())
			.thenComparing(plan -> plan.product() == null ? 0 : Objects.requireNonNullElse(plan.product().coupon().getScope(), 0),
					Comparator.reverseOrder())
			.thenComparing(plan -> plan.order() == null ? 0 : 1)
			.thenComparing(plan -> plan.product() == null ? Long.MAX_VALUE : plan.product().couponId(),
					Comparator.nullsLast(Long::compareTo))
			.thenComparing(plan -> plan.order() == null ? Long.MAX_VALUE : plan.order().couponId(),
					Comparator.nullsLast(Long::compareTo));

	/** 多商品已领券最优组合：优先应付最低，并列时优先使用商品券、商品券让利多、券范围更精确。 */
	private static final Comparator<MultiPlan> MULTI_PLAN_ORDER = Comparator
			.comparing((MultiPlan plan) -> plan.amounts().finalAmount())
			.thenComparing(plan -> plan.products().isEmpty() ? 1 : 0)
			.thenComparing(MultiPlan::productDiscount, Comparator.reverseOrder())
			.thenComparing(plan -> plan.products().stream()
					.map(assignment -> Objects.requireNonNullElse(assignment.coupon().coupon().getScope(), 0))
					.max(Integer::compareTo).orElse(0), Comparator.reverseOrder())
			.thenComparing(plan -> plan.order() == null ? 0 : 1)
			.thenComparing(plan -> plan.order() == null ? Long.MAX_VALUE : plan.order().couponId(),
					Comparator.nullsLast(Long::compareTo));

	private final CheckoutPricingService pricingService;
	private final CouponService couponService;
	private final CheckoutCouponClaimService claimableService;

	@Transactional(readOnly = true)
	public Comparison compare(Long userId, OrderPreviewDTO dto) {
		CheckoutPricingService.Snapshot checkout = pricingService.loadForComparison(userId, dto.getCartItemIds());
		return compareSnapshot(checkout, dto.getOrderUserCouponId(), CheckoutPricingService.selectedProductCoupons(dto),
				couponService.getClaimableCenterCoupons(userId), claimableService.load(userId));
	}

	static Comparison compareSnapshot(CheckoutPricingService.Snapshot checkout, Long selectedOrderCoupon,
	                                  Map<Long, Long> selectedProducts, List<Coupon> claimableCoupons) {
		return compareSnapshot(checkout, selectedOrderCoupon, selectedProducts, claimableCoupons,
				ClaimableOrderCoupons.empty());
	}

	static Comparison compareSnapshot(CheckoutPricingService.Snapshot checkout, Long selectedOrderCoupon,
	                                  Map<Long, Long> selectedProducts, List<Coupon> claimableCoupons,
	                                  ClaimableOrderCoupons claimableOrderCoupons) {
		if (checkout.cartProducts().size() == 1) {
			return compareSingleItem(checkout, selectedOrderCoupon, selectedProducts, claimableCoupons,
					claimableOrderCoupons);
		}
		return compareMultiItem(checkout, selectedOrderCoupon, selectedProducts, claimableCoupons,
				claimableOrderCoupons);
	}

	// ---------------------------------------------------------------------
	// 单商品：商品券 + 订单券组合试算
	// ---------------------------------------------------------------------

	private static Comparison compareSingleItem(CheckoutPricingService.Snapshot checkout, Long selectedOrderCoupon,
	                                            Map<Long, Long> selectedProducts, List<Coupon> claimableCoupons,
	                                            ClaimableOrderCoupons claimableOrderCoupons) {
		OrderPreviewVO preview = checkout.preview(selectedOrderCoupon, selectedProducts);
		Amounts current = amounts(preview);
		Map<Long, BigDecimal> currentDiscounts = preview.getProductCouponDiscountMap();
		Amounts withoutCoupons = amounts(checkout.price(null, Map.of()));

		Map.Entry<Long, Product> itemEntry = checkout.cartProducts().entrySet().iterator().next();
		Long cartItemId = itemEntry.getKey();
		Product product = itemEntry.getValue();
		Long selectedProductCouponId = selectedProducts.get(cartItemId);

		List<ProductChoice> ownedProducts = new ArrayList<>();
		List<OrderChoice> ownedOrders = new ArrayList<>();
		for (var entry : checkout.heldCoupons().entrySet()) {
			Coupon coupon = entry.getValue();
			if (Integer.valueOf(1).equals(coupon.getCouponType())) {
				BigDecimal discount = checkout.cappedProductDiscount(cartItemId, coupon);
				if (discount != null && discount.signum() > 0) {
					ownedProducts.add(new ProductChoice(entry.getKey(), coupon.getId(), coupon, discount));
				}
			} else if (Integer.valueOf(2).equals(coupon.getCouponType())) {
				ownedOrders.add(new OrderChoice(entry.getKey(), coupon.getId(), coupon));
			}
		}

		SinglePlan bestOwnedPlan = bestHeldSinglePlan(checkout, cartItemId, ownedProducts, ownedOrders,
				withoutCoupons.finalAmount());
		Option bestOwned = bestOwnedPlan == null ? null : ownedOption(bestOwnedPlan, cartItemId, product,
				selectedProductCouponId, selectedOrderCoupon, current.finalAmount());

		BigDecimal baselineFinal = bestOwnedPlan == null ? current.finalAmount() : bestOwnedPlan.amounts().finalAmount();

		List<Option> claimable = claimableCenterOptions(checkout, cartItemId, product, ownedProducts, ownedOrders,
				bestOwnedPlan == null ? null : bestOwnedPlan.product(), claimableCoupons, current.finalAmount(),
				baselineFinal);
		List<Option> seckill = claimableSeckillOptions(checkout, cartItemId, product, ownedProducts,
				claimableOrderCoupons.seckill(), current.finalAmount(), baselineFinal);
		List<Option> points = claimablePointsOptions(checkout, cartItemId, product, ownedProducts,
				claimableOrderCoupons.points(), current.finalAmount(), baselineFinal);

		int unappliedProducts = selectedProducts.size() - currentDiscounts.size();
		return new Comparison(current, withoutCoupons, bestOwned, claimable, unappliedProducts, seckill, points);
	}

	private static SinglePlan bestHeldSinglePlan(CheckoutPricingService.Snapshot checkout, Long cartItemId,
	                                             List<ProductChoice> ownedProducts, List<OrderChoice> ownedOrders,
	                                             BigDecimal withoutCouponsFinal) {
		List<SinglePlan> plans = new ArrayList<>();
		for (ProductChoice product : withNone(ownedProducts)) {
			Map<Long, BigDecimal> discounts = product == null ? Map.of() : Map.of(cartItemId, product.discount());
			for (OrderChoice order : withNone(ownedOrders)) {
				OrderPreviewVO trial;
				if (order == null) {
					trial = checkout.price(null, discounts);
				} else {
					trial = checkout.price(order.userCouponId(), discounts);
					if (!Boolean.TRUE.equals(trial.getOrderCouponUsable())) continue;
				}
				if (trial.getFinalAmount().signum() <= 0) continue;
				plans.add(new SinglePlan(product, order, amounts(trial)));
			}
		}
		return plans.stream()
				.filter(plan -> plan.amounts().finalAmount().compareTo(withoutCouponsFinal) < 0)
				.min(SINGLE_PLAN_ORDER).orElse(null);
	}

	private static List<Option> claimableCenterOptions(CheckoutPricingService.Snapshot checkout, Long cartItemId,
	                                                     Product product, List<ProductChoice> ownedProducts,
	                                                     List<OrderChoice> ownedOrders, ProductChoice ownedBestProduct,
	                                                     List<Coupon> claimableCoupons,
	                                                     BigDecimal currentFinal, BigDecimal baselineFinal) {
		List<Option> options = new ArrayList<>();
		for (Coupon coupon : claimableCoupons) {
			if (coupon == null || !Integer.valueOf(1).equals(coupon.getCouponType())
					|| coupon.getValidDays() == null || coupon.getValidDays() <= 0) continue;
			BigDecimal discount = checkout.cappedProductDiscount(cartItemId, coupon);
			if (discount == null || discount.signum() <= 0) continue;
			ProductChoice candidateProduct = new ProductChoice(null, coupon.getId(), coupon, discount);

			SinglePlan best = null;
			for (OrderChoice order : withNone(ownedOrders)) {
				Map<Long, BigDecimal> discounts = Map.of(cartItemId, discount);
				OrderPreviewVO trial;
				if (order == null) {
					trial = checkout.price(null, discounts);
				} else {
					trial = checkout.price(order.userCouponId(), discounts);
					if (!Boolean.TRUE.equals(trial.getOrderCouponUsable())) continue;
				}
				if (trial.getFinalAmount().signum() <= 0) continue;
				SinglePlan plan = new SinglePlan(candidateProduct, order, amounts(trial));
				if (best == null || SINGLE_PLAN_ORDER.compare(plan, best) < 0) best = plan;
			}
			if (best == null || best.amounts().finalAmount().compareTo(baselineFinal) >= 0) continue;
			ProductCouponUse upgradeFrom = ownedBestProduct != null
					&& discount.compareTo(ownedBestProduct.discount()) > 0
					? productUse(ownedBestProduct, cartItemId, product) : null;
			options.add(claimableOption(best, "CENTER", cartItemId, product, currentFinal, baselineFinal,
					coupon.getReceiveEnd(), null, null, null, null, null, upgradeFrom));
		}
		return cheapestTiedOptions(options);
	}

	private static List<Option> claimableSeckillOptions(CheckoutPricingService.Snapshot checkout, Long cartItemId,
	                                                    Product product, List<ProductChoice> ownedProducts,
	                                                    List<SeckillCoupon> seckillCoupons, BigDecimal currentFinal,
	                                                    BigDecimal baselineFinal) {
		if (checkout.promotionDiscount().signum() > 0 || seckillCoupons.isEmpty()) return List.of();
		List<Option> options = new ArrayList<>();
		for (SeckillCoupon seckill : seckillCoupons) {
			OrderChoice candidateOrder = new OrderChoice(null, seckill.coupon().getId(), seckill.coupon());
			SinglePlan best = bestPlanWithOrderTemplate(checkout, cartItemId, ownedProducts, candidateOrder);
			if (best == null || best.amounts().finalAmount().compareTo(baselineFinal) >= 0) continue;
			options.add(claimableOption(best, "SECKILL", cartItemId, product, currentFinal, baselineFinal,
					seckill.coupon().getReceiveEnd(), seckill.activityId(), seckill.activityName(),
					seckill.seckillItemId(), null, null, null));
		}
		return cheapestTiedOptions(options);
	}

	private static List<Option> claimablePointsOptions(CheckoutPricingService.Snapshot checkout, Long cartItemId,
	                                                   Product product, List<ProductChoice> ownedProducts,
	                                                   List<PointsCoupon> pointsCoupons, BigDecimal currentFinal,
	                                                   BigDecimal baselineFinal) {
		if (checkout.promotionDiscount().signum() > 0 || pointsCoupons.isEmpty()) return List.of();
		List<Option> options = new ArrayList<>();
		for (PointsCoupon points : pointsCoupons) {
			OrderChoice candidateOrder = new OrderChoice(null, points.coupon().getId(), points.coupon());
			SinglePlan best = bestPlanWithOrderTemplate(checkout, cartItemId, ownedProducts, candidateOrder);
			if (best == null || best.amounts().finalAmount().compareTo(baselineFinal) >= 0) continue;
			options.add(claimableOption(best, "POINTS", cartItemId, product, currentFinal, baselineFinal,
					points.coupon().getReceiveEnd(), null, null, null, points.pointsMallItemId(),
					points.pointsCost(), null));
		}
		return cheapestTiedOptions(options);
	}

	private static SinglePlan bestPlanWithOrderTemplate(CheckoutPricingService.Snapshot checkout, Long cartItemId,
	                                                     List<ProductChoice> ownedProducts, OrderChoice candidateOrder) {
		SinglePlan best = null;
		for (ProductChoice product : withNone(ownedProducts)) {
			Map<Long, BigDecimal> discounts = product == null ? Map.of() : Map.of(cartItemId, product.discount());
			BigDecimal productDiscount = product == null ? ZERO : product.discount();
			BigDecimal afterProducts = checkout.afterProductDiscounts(discounts);
			BigDecimal orderDiscount = checkout.simulatedOrderDiscount(candidateOrder.coupon(), afterProducts);
			if (orderDiscount.signum() <= 0) continue;
			BigDecimal finalAmount = afterProducts.subtract(orderDiscount).max(ZERO);
			if (finalAmount.signum() <= 0) continue;
			Amounts amounts = new Amounts(finalAmount, checkout.promotionDiscount(), productDiscount,
					orderDiscount, null);
			SinglePlan plan = new SinglePlan(product, candidateOrder, amounts);
			if (best == null || SINGLE_PLAN_ORDER.compare(plan, best) < 0) best = plan;
		}
		return best;
	}

	private static Option ownedOption(SinglePlan plan, Long cartItemId, Product product,
	                                  Long selectedProductCouponId, Long selectedOrderCoupon,
	                                  BigDecimal currentFinal) {
		Long planProductUserCouponId = plan.product() == null ? null : plan.product().userCouponId();
		Long planOrderUserCouponId = plan.order() == null ? null : plan.order().userCouponId();
		boolean sameAsCurrent = Objects.equals(planProductUserCouponId, selectedProductCouponId)
				&& Objects.equals(planOrderUserCouponId, selectedOrderCoupon);
		BigDecimal savings = currentFinal.subtract(plan.amounts().finalAmount());
		ProductCouponUse productUse = productUse(plan.product(), cartItemId, product);
		OrderCouponUse orderUse = orderUse(plan.order(), plan.amounts().orderCouponDiscount());
		List<ProductCouponUse> productUses = productUse == null ? List.of() : List.of(productUse);
		Long couponId = plan.product() != null ? plan.product().couponId()
				: (plan.order() != null ? plan.order().couponId() : null);
		Long displayCartItemId = productUse != null ? cartItemId : null;
		String displayProductName = productUse != null ? product.getName() : null;
		String terms = plan.product() != null ? terms(plan.product().coupon())
				: (plan.order() != null ? terms(plan.order().coupon()) : "");
		return new Option(couponId, summary(plan), displayCartItemId, displayProductName, terms,
				plan.amounts(), savings, ZERO, null, "OWNED", productUse, orderUse, sameAsCurrent,
				null, null, null, null, null, productUses, null);
	}

	/** 只保留应付最低的推荐；应付并列最低时全部保留，并保持接口返回顺序。 */
	private static List<Option> cheapestTiedOptions(List<Option> options) {
		if (options.isEmpty()) return List.of();
		BigDecimal lowestFinal = options.stream()
				.map(option -> option.amounts().finalAmount())
				.min(BigDecimal::compareTo)
				.orElseThrow();
		return options.stream()
				.filter(option -> option.amounts().finalAmount().compareTo(lowestFinal) == 0)
				.toList();
	}

	private static Option claimableOption(SinglePlan plan, String source, Long cartItemId, Product product,
	                                      BigDecimal currentFinal, BigDecimal baselineFinal,
	                                      LocalDateTime receiveEnd, Long activityId, String activityName,
	                                      Long seckillItemId, Long pointsMallItemId, Integer pointsCost,
	                                      ProductCouponUse upgradeFrom) {
		BigDecimal finalAmount = plan.amounts().finalAmount();
		ProductCouponUse productUse = productUse(plan.product(), cartItemId, product);
		OrderCouponUse orderUse = orderUse(plan.order(), plan.amounts().orderCouponDiscount());
		List<ProductCouponUse> productUses = productUse == null ? List.of() : List.of(productUse);
		Coupon mainCoupon = "CENTER".equals(source)
				? (plan.product() == null ? null : plan.product().coupon())
				: (plan.order() == null ? null : plan.order().coupon());
		String couponName = mainCoupon == null ? summary(plan) : mainCoupon.getName();
		String terms = mainCoupon == null ? "" : terms(mainCoupon);
		Long couponId = mainCoupon == null ? null : mainCoupon.getId();
		return new Option(couponId, couponName, cartItemId, product.getName(), terms,
				plan.amounts(), currentFinal.subtract(finalAmount), baselineFinal.subtract(finalAmount),
				receiveEnd, source, productUse, orderUse, false, activityId, activityName,
				seckillItemId, pointsMallItemId, pointsCost, productUses, upgradeFrom);
	}

	private static ProductCouponUse productUse(ProductChoice choice, Long cartItemId, Product product) {
		if (choice == null) return null;
		return new ProductCouponUse(choice.userCouponId(), choice.couponId(), choice.coupon().getName(),
				cartItemId, product.getName(), terms(choice.coupon()), choice.coupon().getScope(), choice.discount());
	}

	private static OrderCouponUse orderUse(OrderChoice choice, BigDecimal discount) {
		if (choice == null) return null;
		return new OrderCouponUse(choice.userCouponId(), choice.couponId(), choice.coupon().getName(),
				terms(choice.coupon()), discount == null ? ZERO : discount);
	}

	private static String summary(SinglePlan plan) {
		List<String> names = new ArrayList<>();
		if (plan.product() != null) names.add(plan.product().coupon().getName());
		if (plan.order() != null) names.add(plan.order().coupon().getName());
		return String.join(" + ", names);
	}

	private static <T> List<T> withNone(List<T> items) {
		List<T> result = new ArrayList<>(items.size() + 1);
		result.add(null);
		result.addAll(items);
		return result;
	}

	private record ProductChoice(Long userCouponId, Long couponId, Coupon coupon, BigDecimal discount) {}
	private record OrderChoice(Long userCouponId, Long couponId, Coupon coupon, BigDecimal discount) {
		OrderChoice(Long userCouponId, Long couponId, Coupon coupon) {
			this(userCouponId, couponId, coupon, null);
		}
	}
	private record SinglePlan(ProductChoice product, OrderChoice order, Amounts amounts) {}

	// ---------------------------------------------------------------------
	// 多商品：商品券按商品位做最大权二分图匹配 + 1 张订单券
	// ---------------------------------------------------------------------

	private static Comparison compareMultiItem(CheckoutPricingService.Snapshot checkout, Long selectedOrderCoupon,
	                                           Map<Long, Long> selectedProducts, List<Coupon> claimableCoupons,
	                                           ClaimableOrderCoupons claimableOrderCoupons) {
		OrderPreviewVO preview = checkout.preview(selectedOrderCoupon, selectedProducts);
		Amounts current = amounts(preview);
		Map<Long, BigDecimal> currentDiscounts = preview.getProductCouponDiscountMap();
		Amounts withoutCoupons = amounts(checkout.price(null, Map.of()));

		List<MultiCoupon> ownedProducts = new ArrayList<>();
		List<OrderChoice> ownedOrders = new ArrayList<>();
		for (var entry : checkout.heldCoupons().entrySet()) {
			Coupon coupon = entry.getValue();
			if (Integer.valueOf(1).equals(coupon.getCouponType())) {
				if (appliesToAnyItem(checkout, coupon)) {
					ownedProducts.add(new MultiCoupon(entry.getKey(), coupon.getId(), coupon));
				}
			} else if (Integer.valueOf(2).equals(coupon.getCouponType())) {
				ownedOrders.add(new OrderChoice(entry.getKey(), coupon.getId(), coupon));
			}
		}

		MultiPlan bestOwnedPlan = bestHeldMultiPlan(checkout, ownedProducts, ownedOrders,
				withoutCoupons.finalAmount());
		Option bestOwned = bestOwnedPlan == null ? null : multiOwnedOption(bestOwnedPlan, selectedProducts,
				selectedOrderCoupon, current.finalAmount());
		BigDecimal baselineFinal = bestOwnedPlan == null ? current.finalAmount() : bestOwnedPlan.amounts().finalAmount();
		Map<Long, MultiAssignment> topOwnedByItem = new LinkedHashMap<>();
		if (bestOwnedPlan != null) {
			for (MultiAssignment assignment : bestOwnedPlan.products()) {
				topOwnedByItem.put(assignment.cartItemId(), assignment);
			}
		}

		List<Option> claimable = claimableMultiCenterOptions(checkout, ownedProducts, ownedOrders, claimableCoupons,
				topOwnedByItem, current.finalAmount(), baselineFinal);
		List<Option> seckill = claimableMultiSeckillOptions(checkout, ownedProducts, claimableOrderCoupons.seckill(),
				current.finalAmount(), baselineFinal);
		List<Option> points = claimableMultiPointsOptions(checkout, ownedProducts, claimableOrderCoupons.points(),
				current.finalAmount(), baselineFinal);

		int unappliedProducts = selectedProducts.size() - currentDiscounts.size();
		return new Comparison(current, withoutCoupons, bestOwned, claimable, unappliedProducts, seckill, points);
	}

	private static MultiPlan bestHeldMultiPlan(CheckoutPricingService.Snapshot checkout, List<MultiCoupon> ownedProducts,
	                                           List<OrderChoice> ownedOrders, BigDecimal withoutCouponsFinal) {
		List<MultiAssignment> assignments = positiveAssignments(checkout, ownedProducts);
		MultiPlan best = bestOrderPlanForAssignments(checkout, assignments, ownedOrders);
		if (best == null || best.amounts().finalAmount().compareTo(withoutCouponsFinal) >= 0) return null;
		return best;
	}

	private static MultiPlan bestOrderPlanForAssignments(CheckoutPricingService.Snapshot checkout,
	                                                     List<MultiAssignment> assignments,
	                                                     List<OrderChoice> ownedOrders) {
		Map<Long, BigDecimal> discounts = discountMap(assignments);
		MultiPlan best = null;
		OrderPreviewVO noOrderTrial = checkout.price(null, discounts);
		if (noOrderTrial.getFinalAmount().signum() > 0) {
			best = new MultiPlan(assignments, null, amounts(noOrderTrial));
		}
		for (OrderChoice order : ownedOrders) {
			OrderPreviewVO trial = checkout.price(order.userCouponId(), discounts);
			if (!Boolean.TRUE.equals(trial.getOrderCouponUsable())) continue;
			if (trial.getFinalAmount().signum() <= 0) continue;
			MultiPlan plan = new MultiPlan(assignments, order, amounts(trial));
			if (best == null || MULTI_PLAN_ORDER.compare(plan, best) < 0) best = plan;
		}
		return best;
	}

	private static List<Option> claimableMultiCenterOptions(CheckoutPricingService.Snapshot checkout,
	                                                        List<MultiCoupon> ownedProducts,
	                                                        List<OrderChoice> ownedOrders,
	                                                        List<Coupon> claimableCoupons,
	                                                        Map<Long, MultiAssignment> topOwnedByItem,
	                                                        BigDecimal currentFinal, BigDecimal baselineFinal) {
		List<MultiCoupon> claimables = new ArrayList<>();
		for (Coupon coupon : claimableCoupons) {
			if (coupon == null || !Integer.valueOf(1).equals(coupon.getCouponType())
					|| coupon.getValidDays() == null || coupon.getValidDays() <= 0) continue;
			if (!appliesToAnyItem(checkout, coupon)) continue;
			// 已领过同一券种但未达每人限领时，仍可再领一张用于其他商品。
			claimables.add(new MultiCoupon(null, coupon.getId(), coupon));
		}
		if (claimables.isEmpty()) return List.of();

		List<MultiCoupon> allCoupons = new ArrayList<>(ownedProducts.size() + claimables.size());
		allCoupons.addAll(ownedProducts);
		allCoupons.addAll(claimables);
		List<MultiAssignment> assignments = positiveAssignments(checkout, allCoupons, topOwnedByItem);
		List<MultiAssignment> chosenClaimables = assignments.stream()
				.filter(assignment -> assignment.coupon().userCouponId() == null)
				.toList();
		if (chosenClaimables.isEmpty()) return List.of();
		MultiPlan bestPlan = bestOrderPlanForAssignments(checkout, assignments, ownedOrders);
		if (bestPlan == null) return List.of();
		BigDecimal finalAmount = bestPlan.amounts().finalAmount();
		if (finalAmount.compareTo(baselineFinal) >= 0) return List.of();

		OrderCouponUse orderUse = orderUse(bestPlan.order(), bestPlan.amounts().orderCouponDiscount());
		List<ProductCouponUse> productUses = multiProductUses(assignments);
		List<Option> options = new ArrayList<>();
		for (MultiAssignment chosen : chosenClaimables) {
			Coupon coupon = chosen.coupon().coupon();
			MultiAssignment topOwned = topOwnedByItem.get(chosen.cartItemId());
			ProductCouponUse upgradeFrom = topOwned != null
					&& chosen.discount().compareTo(topOwned.discount()) > 0
					? multiProductUse(topOwned) : null;
			options.add(new Option(coupon.getId(), coupon.getName(), chosen.cartItemId(),
					chosen.product().getName(), terms(coupon), bestPlan.amounts(),
					currentFinal.subtract(finalAmount), baselineFinal.subtract(finalAmount),
					coupon.getReceiveEnd(), "CENTER", multiProductUse(chosen), orderUse, false,
					null, null, null, null, null, productUses, upgradeFrom));
		}
		return cheapestTiedOptions(options);
	}

	private static List<Option> claimableMultiSeckillOptions(CheckoutPricingService.Snapshot checkout,
	                                                         List<MultiCoupon> ownedProducts,
	                                                         List<SeckillCoupon> seckillCoupons,
	                                                         BigDecimal currentFinal, BigDecimal baselineFinal) {
		if (checkout.promotionDiscount().signum() > 0 || seckillCoupons.isEmpty()) return List.of();
		List<MultiAssignment> assignments = positiveAssignments(checkout, ownedProducts);
		List<Option> options = new ArrayList<>();
		for (SeckillCoupon seckill : seckillCoupons) {
			MultiPlan plan = simulatedOrderPlan(checkout, assignments, seckill.coupon());
			if (plan == null || plan.amounts().finalAmount().compareTo(baselineFinal) >= 0) continue;
			options.add(multiOrderOption(plan, seckill.coupon(), currentFinal, baselineFinal, "SECKILL",
					seckill.activityId(), seckill.activityName(), seckill.seckillItemId(), null, null));
		}
		return cheapestTiedOptions(options);
	}

	private static List<Option> claimableMultiPointsOptions(CheckoutPricingService.Snapshot checkout,
	                                                        List<MultiCoupon> ownedProducts,
	                                                        List<PointsCoupon> pointsCoupons,
	                                                        BigDecimal currentFinal, BigDecimal baselineFinal) {
		if (checkout.promotionDiscount().signum() > 0 || pointsCoupons.isEmpty()) return List.of();
		List<MultiAssignment> assignments = positiveAssignments(checkout, ownedProducts);
		List<Option> options = new ArrayList<>();
		for (PointsCoupon points : pointsCoupons) {
			MultiPlan plan = simulatedOrderPlan(checkout, assignments, points.coupon());
			if (plan == null || plan.amounts().finalAmount().compareTo(baselineFinal) >= 0) continue;
			options.add(multiOrderOption(plan, points.coupon(), currentFinal, baselineFinal, "POINTS",
					null, null, null, points.pointsMallItemId(), points.pointsCost()));
		}
		return cheapestTiedOptions(options);
	}

	private static MultiPlan simulatedOrderPlan(CheckoutPricingService.Snapshot checkout,
	                                            List<MultiAssignment> assignments, Coupon orderCoupon) {
		Map<Long, BigDecimal> discounts = discountMap(assignments);
		BigDecimal productDiscount = sumDiscount(assignments);
		BigDecimal afterProducts = checkout.afterProductDiscounts(discounts);
		BigDecimal orderDiscount = checkout.simulatedOrderDiscount(orderCoupon, afterProducts);
		if (orderDiscount.signum() <= 0) return null;
		BigDecimal finalAmount = afterProducts.subtract(orderDiscount).max(ZERO);
		if (finalAmount.signum() <= 0) return null;
		Amounts amounts = new Amounts(finalAmount, checkout.promotionDiscount(), productDiscount, orderDiscount, null);
		return new MultiPlan(assignments, new OrderChoice(null, orderCoupon.getId(), orderCoupon), amounts);
	}

	private static Option multiOwnedOption(MultiPlan plan, Map<Long, Long> selectedProducts,
	                                       Long selectedOrderCoupon, BigDecimal currentFinal) {
		List<ProductCouponUse> productUses = multiProductUses(plan.products());
		OrderCouponUse orderUse = orderUse(plan.order(), plan.amounts().orderCouponDiscount());
		ProductCouponUse primary = productUses.size() == 1 ? productUses.getFirst() : null;
		Long couponId = primary != null ? primary.couponId()
				: (orderUse != null ? orderUse.couponId()
				: (productUses.isEmpty() ? null : productUses.getFirst().couponId()));
		String planSummary = multiSummary(plan);
		boolean sameAsCurrent = sameAsCurrent(plan, selectedProducts, selectedOrderCoupon);
		return new Option(couponId, planSummary, primary == null ? null : primary.cartItemId(),
				primary == null ? null : primary.productName(), primary == null ? "" : primary.terms(),
				plan.amounts(), currentFinal.subtract(plan.amounts().finalAmount()), ZERO, null, "OWNED",
				primary, orderUse, sameAsCurrent, null, null, null, null, null, productUses, null);
	}

	private static Option multiOrderOption(MultiPlan plan, Coupon mainCoupon, BigDecimal currentFinal,
	                                       BigDecimal baselineFinal, String source, Long activityId,
	                                       String activityName, Long seckillItemId, Long pointsMallItemId,
	                                       Integer pointsCost) {
		List<ProductCouponUse> productUses = multiProductUses(plan.products());
		ProductCouponUse primary = productUses.size() == 1 ? productUses.getFirst() : null;
		OrderCouponUse orderUse = new OrderCouponUse(null, mainCoupon.getId(), mainCoupon.getName(),
				terms(mainCoupon), plan.amounts().orderCouponDiscount());
		BigDecimal finalAmount = plan.amounts().finalAmount();
		return new Option(mainCoupon.getId(), mainCoupon.getName(),
				primary == null ? null : primary.cartItemId(), primary == null ? null : primary.productName(),
				terms(mainCoupon), plan.amounts(), currentFinal.subtract(finalAmount),
				baselineFinal.subtract(finalAmount), mainCoupon.getReceiveEnd(), source,
				primary, orderUse, false, activityId, activityName, seckillItemId, pointsMallItemId,
				pointsCost, productUses, null);
	}

	private static boolean sameAsCurrent(MultiPlan plan, Map<Long, Long> selectedProducts, Long selectedOrderCoupon) {
		Map<Long, Long> selected = new LinkedHashMap<>();
		for (var entry : selectedProducts.entrySet()) {
			if (entry.getValue() != null) selected.put(entry.getKey(), entry.getValue());
		}
		Map<Long, Long> planProducts = new LinkedHashMap<>();
		for (MultiAssignment assignment : plan.products()) {
			if (assignment.coupon().userCouponId() != null) {
				planProducts.put(assignment.cartItemId(), assignment.coupon().userCouponId());
			}
		}
		Long planOrder = plan.order() == null ? null : plan.order().userCouponId();
		return selected.equals(planProducts) && Objects.equals(planOrder, selectedOrderCoupon);
	}

	private static List<ProductCouponUse> multiProductUses(List<MultiAssignment> assignments) {
		return assignments.stream().map(CheckoutCouponAdviceService::multiProductUse).toList();
	}

	private static ProductCouponUse multiProductUse(MultiAssignment assignment) {
		Coupon coupon = assignment.coupon().coupon();
		return new ProductCouponUse(assignment.coupon().userCouponId(), assignment.coupon().couponId(),
				coupon.getName(), assignment.cartItemId(), assignment.product().getName(), terms(coupon),
				coupon.getScope(), assignment.discount());
	}

	private static String multiSummary(MultiPlan plan) {
		List<String> names = new ArrayList<>();
		for (MultiAssignment assignment : plan.products()) {
			names.add(assignment.coupon().coupon().getName());
		}
		if (plan.order() != null) names.add(plan.order().coupon().getName());
		return String.join(" + ", names);
	}

	private static boolean appliesToAnyItem(CheckoutPricingService.Snapshot checkout, Coupon coupon) {
		for (Long cartItemId : checkout.cartProducts().keySet()) {
			BigDecimal discount = checkout.cappedProductDiscount(cartItemId, coupon);
			if (discount != null && discount.signum() > 0) return true;
		}
		return false;
	}

	private static BigDecimal sumDiscount(List<MultiAssignment> assignments) {
		return assignments.stream().map(MultiAssignment::discount).reduce(ZERO, BigDecimal::add);
	}

	private static Map<Long, BigDecimal> discountMap(List<MultiAssignment> assignments) {
		Map<Long, BigDecimal> discounts = new LinkedHashMap<>();
		for (MultiAssignment assignment : assignments) {
			discounts.put(assignment.cartItemId(), assignment.discount());
		}
		return discounts;
	}

	/** 最大抵扣若把订单抵成零元，退而寻找仍保持正金额的最大匹配。 */
	private static List<MultiAssignment> positiveAssignments(CheckoutPricingService.Snapshot checkout,
	                                                        List<MultiCoupon> coupons) {
		return positiveAssignments(checkout, coupons, Map.of());
	}

	private static List<MultiAssignment> positiveAssignments(CheckoutPricingService.Snapshot checkout,
	                                                        List<MultiCoupon> coupons,
	                                                        Map<Long, MultiAssignment> topOwnedByItem) {
		BigDecimal available = checkout.afterProductDiscounts(Map.of());
		if (available.signum() <= 0) return List.of();
		List<MultiAssignment> assignments = bestProductAssignments(checkout, coupons, topOwnedByItem);
		if (sumDiscount(assignments).compareTo(available) < 0) return assignments;
		List<MultiAssignment> best = List.of();
		BigDecimal bestDiscount = ZERO;
		for (int skip = 0; skip < coupons.size(); skip++) {
			List<MultiCoupon> reduced = new ArrayList<>(coupons);
			reduced.remove(skip);
			List<MultiAssignment> candidate = bestProductAssignments(checkout, reduced, topOwnedByItem);
			BigDecimal discount = sumDiscount(candidate);
			if (discount.compareTo(available) < 0 && discount.compareTo(bestDiscount) > 0) {
				best = candidate;
				bestDiscount = discount;
			}
		}
		return best;
	}

	/** 每件商品最多配 1 张商品券、每张商品券最多用 1 次；不限制可领券数量。 */
	private static List<MultiAssignment> bestProductAssignments(CheckoutPricingService.Snapshot checkout,
	                                                           List<MultiCoupon> coupons) {
		return bestProductAssignments(checkout, coupons, Map.of());
	}

	private static List<MultiAssignment> bestProductAssignments(CheckoutPricingService.Snapshot checkout,
	                                                           List<MultiCoupon> coupons,
	                                                           Map<Long, MultiAssignment> topOwnedByItem) {
		List<Long> itemIds = new ArrayList<>(checkout.cartProducts().keySet());
		int couponCount = coupons.size();
		int itemCount = itemIds.size();
		if (couponCount == 0 || itemCount == 0) return List.of();

		int source = 0;
		int couponStart = 1;
		int itemStart = couponStart + couponCount;
		int sink = itemStart + itemCount;
		MinCostFlow flow = new MinCostFlow(sink + 1);
		for (int i = 0; i < couponCount; i++) {
			flow.addEdge(source, couponStart + i, 1, 0);
		}
		boolean hasApplicableEdge = false;
		for (int i = 0; i < couponCount; i++) {
			MultiCoupon multiCoupon = coupons.get(i);
			boolean claimable = multiCoupon.userCouponId() == null;
			Coupon coupon = multiCoupon.coupon();
			for (int j = 0; j < itemCount; j++) {
				Long cartItemId = itemIds.get(j);
				BigDecimal discount = checkout.cappedProductDiscount(cartItemId, coupon);
				if (discount == null || discount.signum() <= 0) continue;
				long cents = discount.movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
				if (cents <= 0) continue;
				MultiAssignment topOwned = topOwnedByItem.get(cartItemId);
				long secondary;
				if (claimable) {
					if (topOwned != null) {
						// 上方已有券的商品只接受严格更优的可领券作为升级替换。
						if (discount.compareTo(topOwned.discount()) <= 0) continue;
						secondary = -CLAIMABLE_MATCH_PRIORITY - 10;
					} else {
						// 上方没券的商品优先推荐一张可领券，能省一点是一点。
						secondary = -CLAIMABLE_MATCH_PRIORITY;
					}
				} else {
					secondary = topOwned != null
							&& Objects.equals(topOwned.coupon().userCouponId(), multiCoupon.userCouponId()) ? -5 : 0;
				}
				long cost = -cents * 1_000_000L + secondary;
				flow.addEdge(couponStart + i, itemStart + j, 1, cost);
				hasApplicableEdge = true;
			}
		}
		if (!hasApplicableEdge) return List.of();
		for (int j = 0; j < itemCount; j++) {
			flow.addEdge(itemStart + j, sink, 1, 0);
		}
		flow.augmentWhileNegative(source, sink);

		List<MultiAssignment> result = new ArrayList<>();
		for (int i = 0; i < couponCount; i++) {
			for (MinCostFlow.Edge edge : flow.edges(couponStart + i)) {
				if (edge.cap != 0 || edge.cost >= 0) continue;
				if (edge.to < itemStart || edge.to >= itemStart + itemCount) continue;
				int j = edge.to - itemStart;
				Long cartItemId = itemIds.get(j);
				MultiCoupon coupon = coupons.get(i);
				BigDecimal discount = checkout.cappedProductDiscount(cartItemId, coupon.coupon());
				if (discount == null || discount.signum() <= 0) continue;
				result.add(new MultiAssignment(cartItemId, checkout.cartProducts().get(cartItemId), coupon, discount));
			}
		}
		result.sort(Comparator.comparing(MultiAssignment::cartItemId));
		return result;
	}

	private static final class MinCostFlow {
		private final List<Edge>[] graph;

		private MinCostFlow(int nodeCount) {
			@SuppressWarnings("unchecked")
			List<Edge>[] created = new List[nodeCount];
			for (int i = 0; i < nodeCount; i++) created[i] = new ArrayList<>();
			graph = created;
		}

		private List<Edge> edges(int node) {
			return graph[node];
		}

		private void addEdge(int from, int to, int capacity, long cost) {
			Edge forward = new Edge(to, graph[to].size(), capacity, cost);
			Edge reverse = new Edge(from, graph[from].size(), 0, -cost);
			graph[from].add(forward);
			graph[to].add(reverse);
		}

		private void augmentWhileNegative(int source, int sink) {
			int nodeCount = graph.length;
			long infinity = Long.MAX_VALUE / 4;
			while (true) {
				long[] dist = new long[nodeCount];
				Arrays.fill(dist, infinity);
				dist[source] = 0;
				int[] prevNode = new int[nodeCount];
				int[] prevEdge = new int[nodeCount];
				Arrays.fill(prevNode, -1);
				for (int iteration = 0; iteration < nodeCount - 1; iteration++) {
					boolean changed = false;
					for (int v = 0; v < nodeCount; v++) {
						if (dist[v] == infinity) continue;
						for (int ei = 0; ei < graph[v].size(); ei++) {
							Edge edge = graph[v].get(ei);
							if (edge.cap <= 0) continue;
							long nextDist = dist[v] + edge.cost;
							if (nextDist < dist[edge.to]) {
								dist[edge.to] = nextDist;
								prevNode[edge.to] = v;
								prevEdge[edge.to] = ei;
								changed = true;
							}
						}
					}
					if (!changed) break;
				}
				if (dist[sink] == infinity || dist[sink] >= 0) break;
				int v = sink;
				while (v != source) {
					int pv = prevNode[v];
					int pe = prevEdge[v];
					Edge edge = graph[pv].get(pe);
					edge.cap -= 1;
					graph[v].get(edge.rev).cap += 1;
					v = pv;
				}
			}
		}

		private static final class Edge {
			private final int to;
			private final int rev;
			private int cap;
			private final long cost;

			private Edge(int to, int rev, int cap, long cost) {
				this.to = to;
				this.rev = rev;
				this.cap = cap;
				this.cost = cost;
			}
		}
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
	                         List<Option> claimableOptions, int unappliedProductCoupons,
	                         List<Option> seckillOptions, List<Option> pointsOptions) {
		public Comparison(Amounts current, Amounts withoutCoupons, Option bestOwned,
		                  List<Option> claimableOptions, int unappliedProductCoupons) {
			this(current, withoutCoupons, bestOwned, claimableOptions, unappliedProductCoupons, List.of(), List.of());
		}
	}

	public record Amounts(BigDecimal finalAmount, BigDecimal promotionDiscount, BigDecimal productCouponDiscount,
	                      BigDecimal orderCouponDiscount, String orderCouponReason) {}

	public record ProductCouponUse(Long userCouponId, Long couponId, String couponName, Long cartItemId,
	                               String productName, String terms, Integer scope, BigDecimal discountAmount) {}

	public record OrderCouponUse(Long userCouponId, Long couponId, String couponName, String terms,
	                             BigDecimal discountAmount) {}

	public record Option(Long couponId, String couponName, Long cartItemId, String productName, String terms,
	                     Amounts amounts, BigDecimal savingsFromCurrent, BigDecimal savingsFromBestOwned,
	                     LocalDateTime receiveEnd, String source, ProductCouponUse productCoupon,
	                     OrderCouponUse orderCoupon, boolean sameAsCurrent, Long activityId,
	                     String activityName, Long seckillItemId, Long pointsMallItemId, Integer pointsCost,
	                     List<ProductCouponUse> productCoupons, ProductCouponUse upgradeFrom) {}

	private record MultiCoupon(Long userCouponId, Long couponId, Coupon coupon) {}
	private record MultiAssignment(Long cartItemId, Product product, MultiCoupon coupon, BigDecimal discount) {}
	private record MultiPlan(List<MultiAssignment> products, OrderChoice order, Amounts amounts) {
		private BigDecimal productDiscount() {
			return products.stream().map(MultiAssignment::discount).reduce(ZERO, BigDecimal::add);
		}
	}
}