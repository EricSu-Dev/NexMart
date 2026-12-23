package com.nex.nexmart.service.impl.order;

import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.dto.order.OrderPreviewDTO;
import com.nex.nexmart.model.entity.CartItem;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.coupon.CouponUser;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.model.vo.order.OrderPreviewVO;
import com.nex.nexmart.service.intf.CartItemService;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.coupon.CouponService;
import com.nex.nexmart.service.intf.coupon.CouponUserService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class CheckoutPricingService {
	private final CartItemService cartItemService;
	private final ProductService productService;
	private final PromotionService promotionService;
	private final CouponUserService couponUserService;
	private final CouponService couponService;
	private final ProductSpecService productSpecService;

	public OrderPreviewVO preview(Long userId, OrderPreviewDTO dto) {
		Set<Long> couponIds = new HashSet<>(selectedProductCoupons(dto).values());
		if (dto.getOrderUserCouponId() != null) couponIds.add(dto.getOrderUserCouponId());
		Snapshot snapshot = load(userId, dto.getCartItemIds(), couponIds);
		return snapshot.preview(dto.getOrderUserCouponId(), selectedProductCoupons(dto));
	}

	Snapshot loadForComparison(Long userId, List<Long> cartItemIds) {
		return load(userId, cartItemIds, null);
	}

	static Map<Long, Long> selectedProductCoupons(OrderPreviewDTO dto) {
		return dto.getProductCouponMap() == null ? Map.of() : dto.getProductCouponMap();
	}

	private Snapshot load(Long userId, List<Long> cartItemIds, Set<Long> requestedCouponIds) {
		Set<Long> ids = new HashSet<>(cartItemIds);
		if (ids.isEmpty()) throw new BusinessException("请选择商品");
		List<CartItem> items = cartItemService.lambdaQuery().eq(CartItem::getUserId, userId)
				.in(CartItem::getId, ids).orderByAsc(CartItem::getId).list();
		if (items.size() != ids.size()) throw new BusinessException("部分购物车商品已失效，请返回购物车确认");

		List<Long> productIds = items.stream().map(CartItem::getProductId).distinct().toList();
		List<Product> products = productService.listByIds(productIds);
		if (products.size() != productIds.size()) throw new BusinessException("部分商品已失效，请返回购物车确认");
		Map<Long, Product> productsById = products.stream().collect(Collectors.toMap(Product::getId, Function.identity()));
		validateSelectedSpecs(items, productsById);
		List<Long> categoryIds = products.stream().map(Product::getCategoryId).distinct().toList();
		List<Promotion> promotions = promotionService.getActivePromotionList(productIds, categoryIds);

		Map<Long, Product> cartProducts = new LinkedHashMap<>();
		Map<Long, BigDecimal> lineAmounts = new HashMap<>();
		BigDecimal original = BigDecimal.ZERO;
		BigDecimal promotionDiscount = BigDecimal.ZERO;
		for (CartItem item : items) {
			Product product = productsById.get(item.getProductId());
			cartProducts.put(item.getId(), product);
			BigDecimal quantity = BigDecimal.valueOf(item.getQuantity());
			BigDecimal price = product.getPrice();
			original = original.add(price.multiply(quantity));
			Promotion promotion = promotionService.findBestPromotion(product, promotions);
			BigDecimal discounted = promotionService.calcDiscountedPrice(price, promotion);
			lineAmounts.put(item.getId(), (discounted == null ? price : discounted).multiply(quantity).max(BigDecimal.ZERO));
			if (discounted != null) promotionDiscount = promotionDiscount.add(price.subtract(discounted).multiply(quantity));
		}
		return new Snapshot(cartProducts, loadHeldCoupons(userId, requestedCouponIds), original, promotionDiscount, lineAmounts);
	}

	private void validateSelectedSpecs(List<CartItem> items, Map<Long, Product> products) {
		List<Long> specIds = items.stream().map(CartItem::getSpecId).filter(Objects::nonNull).distinct().toList();
		Map<Long, ProductSpec> specs = specIds.isEmpty() ? Map.of() : productSpecService.listByIds(specIds).stream()
				.collect(Collectors.toMap(ProductSpec::getId, Function.identity()));
		for (CartItem item : items) {
			Long specId = item.getSpecId();
			Product product = products.get(item.getProductId());
			ProductSpec spec = specId == null ? null : specs.get(specId);
			boolean hasSpec = Objects.equals(product.getHasSpec(), 1);
			if (hasSpec != (specId != null) || (specId != null
					&& (spec == null || !Objects.equals(spec.getProductId(), product.getId())))) {
				throw new BusinessException("所选商品规格已失效，请返回购物车重新选择");
			}
		}
	}

	private Map<Long, Coupon> loadHeldCoupons(Long userId, Set<Long> requestedIds) {
		if (requestedIds != null && requestedIds.isEmpty()) return Map.of();
		var query = couponUserService.lambdaQuery().eq(CouponUser::getUserId, userId)
				.eq(CouponUser::getStatus, 0).ge(CouponUser::getExpireAt, LocalDateTime.now());
		if (requestedIds != null) query.in(CouponUser::getId, requestedIds);
		List<CouponUser> owned = query.list();
		if (owned.isEmpty()) return Map.of();
		List<Long> templateIds = owned.stream().map(CouponUser::getCouponId).distinct().toList();
		Map<Long, Coupon> templates = couponService.listByIds(templateIds).stream()
				.collect(Collectors.toMap(Coupon::getId, Function.identity()));
		Map<Long, Coupon> result = new HashMap<>();
		for (CouponUser userCoupon : owned) {
			Coupon coupon = templates.get(userCoupon.getCouponId());
			if (coupon != null) result.put(userCoupon.getId(), coupon);
		}
		return result;
	}

	static BigDecimal productDiscount(Product product, Coupon coupon) {
		if (product == null || coupon == null || !Integer.valueOf(1).equals(coupon.getCouponType()) || coupon.getScope() == null) return null;
		boolean applies = switch (coupon.getScope()) {
			case 1 -> true;
			case 2 -> coupon.getScopeId() != null && Objects.equals(product.getCategoryId(), coupon.getScopeId());
			case 3 -> coupon.getScopeId() != null && Objects.equals(product.getId(), coupon.getScopeId());
			default -> false;
		};
		if (!applies || coupon.getDiscountType() == null) return null;
		BigDecimal price = product.getPrice();
		return switch (coupon.getDiscountType()) {
			case 1 -> coupon.getMinAmount() != null && price.compareTo(coupon.getMinAmount()) >= 0 ? coupon.getDiscountAmount() : null;
			case 2 -> percentageDiscount(price, coupon);
			case 3 -> coupon.getDiscountAmount();
			default -> null;
		};
	}

	private static BigDecimal percentageDiscount(BigDecimal amount, Coupon coupon) {
		return coupon.getDiscountRate() == null ? null
				: amount.subtract(amount.multiply(coupon.getDiscountRate()).setScale(2, RoundingMode.HALF_UP));
	}

	record Snapshot(Map<Long, Product> cartProducts, Map<Long, Coupon> heldCoupons,
	                BigDecimal originalAmount, BigDecimal promotionDiscount, Map<Long, BigDecimal> lineAmounts) {
		Snapshot(Map<Long, Product> products, Map<Long, Coupon> coupons, BigDecimal original, BigDecimal promotion) {
			this(products, coupons, original, promotion, products.entrySet().stream()
					.collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getPrice())));
		}

		BigDecimal cappedProductDiscount(Long cartItemId, Coupon coupon) {
			BigDecimal discount = productDiscount(cartProducts.get(cartItemId), coupon);
			BigDecimal lineAmount = lineAmounts.get(cartItemId);
			return discount == null || lineAmount == null ? null : discount.max(BigDecimal.ZERO).min(lineAmount);
		}

		BigDecimal afterProductDiscounts(Map<Long, BigDecimal> discounts) {
			BigDecimal productDiscount = discounts.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
			return originalAmount.subtract(promotionDiscount).subtract(productDiscount).max(BigDecimal.ZERO);
		}

		BigDecimal simulatedOrderDiscount(Coupon coupon, BigDecimal afterProducts) {
			if (coupon == null || !Integer.valueOf(2).equals(coupon.getCouponType())
					|| promotionDiscount.signum() > 0) return BigDecimal.ZERO;
			BigDecimal discount = null;
			if (Integer.valueOf(2).equals(coupon.getDiscountType())) {
				discount = percentageDiscount(afterProducts, coupon);
			}
			if (Integer.valueOf(3).equals(coupon.getDiscountType())) {
				discount = coupon.getDiscountAmount();
			}
			if (discount == null) return BigDecimal.ZERO;
			return discount.max(BigDecimal.ZERO).min(afterProducts.max(BigDecimal.ZERO));
		}

		OrderPreviewVO preview(Long orderCouponId, Map<Long, Long> selectedProducts) {
			Map<Long, BigDecimal> discounts = new LinkedHashMap<>();
			Set<Long> appliedCouponIds = new HashSet<>();
			for (Map.Entry<Long, Long> entry : selectedProducts.entrySet()) {
				if (entry.getValue() == null) continue;
				BigDecimal discount = cappedProductDiscount(entry.getKey(), heldCoupons.get(entry.getValue()));
				if (discount == null) continue;
				if (!appliedCouponIds.add(entry.getValue())) throw new BusinessException("同一张商品券只能使用一次");
				discounts.put(entry.getKey(), discount);
			}
			return price(orderCouponId, discounts);
		}

		OrderPreviewVO price(Long orderCouponId, Map<Long, BigDecimal> discounts) {
			OrderPreviewVO result = new OrderPreviewVO();
			result.setOriginalAmount(originalAmount);
			result.setPromotionTotalDiscount(promotionDiscount);
			BigDecimal productDiscount = discounts.values().stream().reduce(BigDecimal.ZERO, BigDecimal::add);
			result.setProductCouponTotalDiscount(productDiscount);
			result.setProductCouponDiscountMap(discounts);
			BigDecimal afterProducts = originalAmount.subtract(promotionDiscount).subtract(productDiscount);
			result.setFinalAmount(afterProducts.max(BigDecimal.ZERO));
			if (orderCouponId == null) return result;

			result.setOrderCouponUsable(false);
			Coupon coupon = heldCoupons.get(orderCouponId);
			if (coupon == null || !Integer.valueOf(2).equals(coupon.getCouponType())) {
				result.setOrderCouponUsableReason("此订单券不存在或已使用或已过期");
				return result;
			}
			if (promotionDiscount.signum() > 0) {
				result.setOrderCouponUsableReason("此订单券不能与该订单的促销活动叠加使用");
				return result;
			}
			BigDecimal discount = null;
			if (Integer.valueOf(2).equals(coupon.getDiscountType())) discount = percentageDiscount(afterProducts, coupon);
			if (Integer.valueOf(3).equals(coupon.getDiscountType())) discount = coupon.getDiscountAmount();
			if (discount == null) {
				result.setOrderCouponUsableReason("此订单券的优惠方式不适用于当前订单");
				return result;
			}
			result.setOrderCouponUsable(true);
			discount = discount.max(BigDecimal.ZERO).min(afterProducts.max(BigDecimal.ZERO));
			result.setOrderCouponDiscount(discount);
			result.setFinalAmount(afterProducts.subtract(discount).max(BigDecimal.ZERO));
			return result;
		}
	}
}
