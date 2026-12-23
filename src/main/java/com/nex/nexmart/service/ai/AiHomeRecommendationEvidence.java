package com.nex.nexmart.service.ai;

import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.vo.coupon.CouponListVO;
import com.nex.nexmart.model.vo.product.BrowseHistoryVO;
import com.nex.nexmart.model.vo.product.FavoriteProductVO;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.coupon.CouponService;
import com.nex.nexmart.service.intf.product.ProductBrowseHistoryService;
import com.nex.nexmart.service.intf.product.ProductFavoriteService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 复用 AI 助手已有的促销、领券、收藏与浏览查询能力，为首页推荐解读补充可核实的具体信息。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AiHomeRecommendationEvidence {
	private static final int RELATED_LIMIT = 2;
	private static final int BROWSE_DAYS = 30;
	private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

	private final PromotionService promotionService;
	private final CouponService couponService;
	private final ProductFavoriteService favoriteService;
	private final ProductBrowseHistoryService historyService;

	/** 返回含优惠规则与截止时间的活动描述；查询失败返回 null，由调用方降级为活动名。 */
	public String promotion(ProductVO product) {
		if (promotionService == null || product == null || product.getId() == null || product.getPrice() == null) return null;
		try {
			Promotion promotion = promotionService.getActivePromotion(product.getId(), product.getCategoryId(), product.getPrice());
			return promotion == null ? null : AiContextService.formatPromotion(promotion);
		} catch (RuntimeException error) {
			log.warn("首页推荐解读查询促销活动失败：{}", error.getClass().getSimpleName());
			return null;
		}
	}

	/** 当前用户可在领券中心领取、且仅适用于该商品的商品券。 */
	public List<String> claimableProductCoupons(Long userId, Long productId) {
		if (couponService == null || userId == null || productId == null) return List.of();
		try {
			return couponService.getAvailableCoupons(userId, null).stream()
					.filter(coupon -> Boolean.TRUE.equals(coupon.getReceivable()))
					.filter(coupon -> Integer.valueOf(3).equals(coupon.getScope()) && productId.equals(coupon.getScopeId()))
					.limit(3)
					.map(this::couponText)
					.toList();
		} catch (RuntimeException error) {
			log.warn("首页推荐解读查询可领商品券失败：{}", error.getClass().getSimpleName());
			return List.of();
		}
	}

	/** 与该商品同分类的收藏记录：是否已收藏当前商品，以及最近收藏的其他商品名称。 */
	public HistoryEvidence favoriteEvidence(Long userId, ProductVO product) {
		if (favoriteService == null || userId == null || product == null || product.getCategoryId() == null) {
			return HistoryEvidence.empty();
		}
		try {
			PageResult<FavoriteProductVO> page = favoriteService.getFavoritePage(userId, 1, RELATED_LIMIT + 1,
					null, product.getCategoryId());
			return toEvidence(page == null ? null : page.getRecords(), product.getId(),
					FavoriteProductVO::getProductId, FavoriteProductVO::getName);
		} catch (RuntimeException error) {
			log.warn("首页推荐解读查询收藏记录失败：{}", error.getClass().getSimpleName());
			return HistoryEvidence.empty();
		}
	}

	/** 最近 30 天与该商品同分类的浏览记录：是否浏览过当前商品，以及最近浏览的其他商品名称。 */
	public HistoryEvidence browseEvidence(Long userId, ProductVO product) {
		if (historyService == null || userId == null || product == null || product.getCategoryId() == null) {
			return HistoryEvidence.empty();
		}
		try {
			PageResult<BrowseHistoryVO> page = historyService.getHistoryPage(userId, 1, RELATED_LIMIT + 1,
					null, product.getCategoryId(), LocalDateTime.now().minusDays(BROWSE_DAYS), null);
			return toEvidence(page == null ? null : page.getRecords(), product.getId(),
					BrowseHistoryVO::getProductId, BrowseHistoryVO::getName);
		} catch (RuntimeException error) {
			log.warn("首页推荐解读查询浏览记录失败：{}", error.getClass().getSimpleName());
			return HistoryEvidence.empty();
		}
	}

	private <T> HistoryEvidence toEvidence(List<T> records, Long currentProductId,
	                                       Function<T, Long> idMapper, Function<T, String> nameMapper) {
		if (records == null || records.isEmpty()) return HistoryEvidence.empty();
		boolean includesCurrent = currentProductId != null
				&& records.stream().anyMatch(item -> currentProductId.equals(idMapper.apply(item)));
		List<String> otherNames = records.stream()
				.filter(item -> currentProductId == null || !currentProductId.equals(idMapper.apply(item)))
				.map(nameMapper)
				.filter(StringUtils::hasText)
				.map(String::strip)
				.distinct()
				.limit(RELATED_LIMIT)
				.toList();
		return new HistoryEvidence(includesCurrent, otherNames);
	}

	private String couponText(CouponListVO coupon) {
		String name = StringUtils.hasText(coupon.getName()) ? coupon.getName().strip() : "商品券";
		List<String> details = new ArrayList<>();
		String terms = couponTerms(coupon);
		if (StringUtils.hasText(terms)) details.add(terms);
		if (coupon.getReceiveEnd() != null) details.add(coupon.getReceiveEnd().format(DATE_TIME) + " 前可领");
		if (coupon.getValidDays() != null) details.add("领后 " + coupon.getValidDays() + " 天内有效");
		return details.isEmpty() ? name : name + "（" + String.join("，", details) + "）";
	}

	private static String couponTerms(CouponListVO coupon) {
		if (Integer.valueOf(2).equals(coupon.getDiscountType()) && coupon.getDiscountRate() != null) {
			return amount(coupon.getDiscountRate().multiply(BigDecimal.TEN)) + " 折";
		}
		if (coupon.getDiscountAmount() == null) return null;
		String discount = "减 " + amount(coupon.getDiscountAmount()) + " 元";
		if (coupon.getMinAmount() != null && coupon.getMinAmount().signum() > 0) {
			return "满 " + amount(coupon.getMinAmount()) + " 元" + discount;
		}
		return "无门槛" + discount;
	}

	private static String amount(BigDecimal amount) {
		return amount.stripTrailingZeros().toPlainString();
	}

	public record HistoryEvidence(boolean includesCurrent, List<String> otherNames) {
		public HistoryEvidence {
			otherNames = otherNames == null ? List.of() : List.copyOf(otherNames);
		}

		public static HistoryEvidence empty() {
			return new HistoryEvidence(false, List.of());
		}
	}
}