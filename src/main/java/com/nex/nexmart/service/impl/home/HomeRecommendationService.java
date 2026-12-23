package com.nex.nexmart.service.impl.home;

import com.nex.nexmart.common.constant.OrderStatusConstants;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.mapper.HomeRecommendationFeedbackMapper;
import com.nex.nexmart.mapper.HomeRecommendationFeedbackMapper.Feedback;
import com.nex.nexmart.mapper.ProductBrowseHistoryMapper;
import com.nex.nexmart.mapper.ProductFavoriteMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.ReviewMapper;
import com.nex.nexmart.mapper.base.ReviewMapper.RatingSummary;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.service.impl.home.CategoryRepurchasePolicy.Tier;
import com.nex.nexmart.service.intf.CategoryService;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.home.HomeSectionService.PreferenceSignal;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationBasis;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationFeedbackReason;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationSource;
import com.nex.nexmart.service.intf.product.ProductService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class HomeRecommendationService {
	private static final int PURCHASE_DAYS = 90;
	private static final int BROWSE_DAYS = 30;
	private static final int MIN_PER_CATEGORY = 20;
	private static final int POPULAR_SAMPLE = 50;
	private static final BigDecimal NEAR_PRICE = new BigDecimal("0.90");
	private static final double RATING_PRIOR_SCORE = 4.0;
	private static final double RATING_PRIOR_COUNT = 5;
	private static final double RATING_BASELINE = 3.5;
	private static final double RATING_SPAN = 1.5;
	private static final double RATING_MAX_BONUS = 10.0;

	private final ProductService productService;
	private final ProductMapper productMapper;
	private final OrderItemMapper orderItems;
	private final ProductFavoriteMapper favorites;
	private final ProductBrowseHistoryMapper browseHistory;
	private final HomeRecommendationFeedbackMapper feedback;
	private final PromotionService promotions;
	private final CategoryService categoryService;
	private final ReviewMapper reviews;
	private final CategoryRepurchasePolicy repurchasePolicy;

	Restrictions restrictions(Long userId, int threshold) {
		Set<Long> excluded = new HashSet<>(feedback.selectPriceExcludedProductIds(threshold));
		List<Feedback> personal = userId == null ? List.of() : feedback.selectUserFeedback(userId);
		personal.forEach(item -> excluded.add(item.productId()));
		return new Restrictions(excluded, personal);
	}

	List<Selection> select(Long userId, int limit, Restrictions restrictions) {
		LocalDateTime now = LocalDateTime.now();
		List<Long> purchased = userId == null ? List.of() : orderItems.selectRecentPurchasedProductIds(userId,
				OrderStatusConstants.COMPLETED, ReturnOrderStatusConstant.REFUNDED, now.minusDays(PURCHASE_DAYS));
		List<Long> saved = userId == null ? List.of() : favorites.selectRecentFavoriteProductIds(userId);
		List<Long> viewed = userId == null ? List.of() : browseHistory.selectRecentViewedProductIds(userId, now.minusDays(BROWSE_DAYS));

		// 每个行为商品和负反馈商品只批量取一次分类与价格。
		Set<Long> historyIds = Stream.concat(Stream.of(purchased, saved, viewed).flatMap(List::stream),
				restrictions.personal().stream().map(Feedback::productId)).collect(Collectors.toSet());
		Map<Long, Product> history = historyIds.isEmpty() ? Map.of() : productService.lambdaQuery()
				.select(Product::getId, Product::getCategoryId, Product::getPrice)
				.in(Product::getId, historyIds).list().stream().collect(Collectors.toMap(Product::getId, product -> product));

		Map<Long, String> categoryNames = categoryNames(history);
		Map<Long, Tier> categoryTiers = categoryTiers(history, categoryNames);
		Set<Long> excluded = new HashSet<>(restrictions.excluded());
		for (Long productId : purchased) {
			Product product = history.get(productId);
			Tier tier = product == null || product.getCategoryId() == null
					? Tier.MEDIUM : categoryTiers.getOrDefault(product.getCategoryId(), Tier.MEDIUM);
			if (product == null || !repurchasePolicy.keepsPurchased(tier)) excluded.add(productId);
		}

		var preferences = new Preferences(purchasedStrength(purchased, history, categoryTiers),
				categoryStrength(saved, history), categoryStrength(viewed, history), categoryTiers);
		Map<Long, Long> purchaseCounts = categoryCounts(purchased, history);
		Map<Long, Long> favoriteCounts = categoryCounts(saved, history);
		Map<Long, Long> browseCounts = categoryCounts(viewed, history);
		Set<Long> preferredCategories = preferences.categories();
		List<Product> preferred = preferredCategories.isEmpty() ? List.of()
				: productMapper.selectHomePreferenceCandidates(preferredCategories, excluded, Math.max(MIN_PER_CATEGORY, limit));

		List<Product> popular = List.of();
		if (preferred.size() < limit) {
			preferred.forEach(product -> excluded.add(product.getId()));
			int remaining = limit - preferred.size();
			int poolSize = restrictions.personal().isEmpty() ? remaining : Math.max(POPULAR_SAMPLE, remaining);
			popular = productService.lambdaQuery().select(Product::getId, Product::getCategoryId, Product::getPrice, Product::getSales)
					.eq(Product::getStatus, ProductStatusConstant.LISTED).gt(Product::getStock, 0)
					.notIn(!excluded.isEmpty(), Product::getId, excluded)
					.orderByDesc(Product::getSales, Product::getId).last("LIMIT " + poolSize).list();
		}

		List<Product> candidates = Stream.concat(preferred.stream(), popular.stream()).toList();
		var penalties = penalties(restrictions.personal(), history, candidates);
		Map<Long, RatingSummary> ratings = ratingSummaries(candidates);
		var result = new ArrayList<Selection>();
		Set<Long> purchasedIds = new HashSet<>(purchased);
		rank(preferred, preferences, penalties, ratings).stream().limit(limit).forEach(product -> {
			Long categoryId = product.getCategoryId();
			var signals = preferences.signals(categoryId);
			var source = signals.equals(List.of(PreferenceSignal.PURCHASE))
					? RecommendationSource.PURCHASE_HISTORY : RecommendationSource.PERSONALIZED;
			RatingSummary rating = ratings.get(product.getId());
			result.add(new Selection(product.getId(),
					new RecommendationBasis(source, signals, purchasedIds.contains(product.getId()),
							count(purchaseCounts, categoryId), count(favoriteCounts, categoryId), count(browseCounts, categoryId)),
					rating == null ? null : rating.averageRating(), rating == null ? null : rating.reviewCount()));
		});
		rank(popular, preferences, penalties, ratings).stream().limit(limit - result.size())
				.forEach(product -> {
					Long categoryId = product.getCategoryId();
					RatingSummary rating = ratings.get(product.getId());
					result.add(new Selection(product.getId(),
							new RecommendationBasis(RecommendationSource.POPULAR, List.of(), purchasedIds.contains(product.getId()),
									count(purchaseCounts, categoryId), count(favoriteCounts, categoryId), count(browseCounts, categoryId)),
							rating == null ? null : rating.averageRating(), rating == null ? null : rating.reviewCount()));
				});
		return result;
	}

	private Map<Long, String> categoryNames(Map<Long, Product> history) {
		List<Long> categoryIds = history.values().stream().map(Product::getCategoryId)
				.filter(Objects::nonNull).distinct().toList();
		return categoryIds.isEmpty() ? Map.of() : categoryService.getCategoryNameMap(categoryIds);
	}

	private Map<Long, Tier> categoryTiers(Map<Long, Product> history, Map<Long, String> categoryNames) {
		Map<Long, Tier> tiers = new HashMap<>();
		for (Product product : history.values()) {
			Long categoryId = product.getCategoryId();
			if (categoryId != null) tiers.computeIfAbsent(categoryId,
					id -> repurchasePolicy.tierOf(categoryNames.get(id)));
		}
		return tiers;
	}

	private Map<Long, Double> purchasedStrength(List<Long> purchased, Map<Long, Product> history, Map<Long, Tier> tiers) {
		Map<Long, Double> strength = new HashMap<>(categoryStrength(purchased, history));
		strength.replaceAll((categoryId, value) ->
				value * repurchasePolicy.purchaseWeightFactor(tiers.getOrDefault(categoryId, Tier.MEDIUM)));
		return strength;
	}

	private static Map<Long, Long> categoryCounts(List<Long> ids, Map<Long, Product> history) {
		return ids.stream().distinct().map(history::get).filter(Objects::nonNull)
				.filter(product -> product.getCategoryId() != null)
				.collect(Collectors.groupingBy(Product::getCategoryId, Collectors.counting()));
	}

	private static Map<Long, Double> categoryStrength(List<Long> ids, Map<Long, Product> history) {
		Map<Long, Long> counts = categoryCounts(ids, history);
		long max = counts.values().stream().mapToLong(Long::longValue).max().orElse(1);
		return counts.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue() / (double) max));
	}

	private static int count(Map<Long, Long> counts, Long categoryId) {
		return categoryId == null ? 0 : counts.getOrDefault(categoryId, 0L).intValue();
	}

	private Map<Long, RatingSummary> ratingSummaries(List<Product> candidates) {
		List<Long> ids = candidates.stream().map(Product::getId).distinct().toList();
		if (ids.isEmpty()) return Map.of();
		return reviews.selectRatingSummaries(ids).stream()
				.filter(summary -> summary.productId() != null)
				.collect(Collectors.toMap(RatingSummary::productId, summary -> summary, (first, duplicate) -> first));
	}

	private Penalties penalties(List<Feedback> feedbackRows, Map<Long, Product> history, List<Product> candidates) {
		Set<Long> mutedCategories = new HashSet<>();
		var priceReferences = new ArrayList<Product>();
		for (Feedback row : feedbackRows) {
			Product product = history.get(row.productId());
			if (product == null || product.getCategoryId() == null) continue;
			if (RecommendationFeedbackReason.NOT_INTERESTED.name().equals(row.reason())) mutedCategories.add(product.getCategoryId());
			if (RecommendationFeedbackReason.PRICE_TOO_HIGH.name().equals(row.reason())) priceReferences.add(product);
		}
		Set<Long> priceCategories = priceReferences.stream().map(Product::getCategoryId).collect(Collectors.toSet());
		List<Product> comparable = candidates.stream().filter(product -> priceCategories.contains(product.getCategoryId())).toList();
		if (comparable.isEmpty()) return new Penalties(mutedCategories, Set.of());
		var pricesToCheck = Stream.concat(priceReferences.stream(), comparable.stream()).toList();
		var active = promotions.getActivePromotionList(pricesToCheck.stream().map(Product::getId).toList(),
				pricesToCheck.stream().map(Product::getCategoryId).distinct().toList());
		Map<Long, BigDecimal> floorByCategory = new HashMap<>();
		for (Product reference : priceReferences) {
			BigDecimal floor = effectivePrice(reference, active).multiply(NEAR_PRICE);
			floorByCategory.merge(reference.getCategoryId(), floor, BigDecimal::min);
		}
		Set<Long> nearby = comparable.stream()
				.filter(product -> effectivePrice(product, active).compareTo(floorByCategory.get(product.getCategoryId())) >= 0)
				.map(Product::getId).collect(Collectors.toSet());
		return new Penalties(mutedCategories, nearby);
	}

	private BigDecimal effectivePrice(Product product, List<Promotion> active) {
		var promotion = promotions.findBestPromotion(product, active);
		return promotion == null ? product.getPrice() : promotions.calcDiscountedPrice(product.getPrice(), promotion);
	}

	private static List<Product> rank(List<Product> products, Preferences preferences, Penalties penalties,
	                                  Map<Long, RatingSummary> ratings) {
		int maxSales = products.stream().mapToInt(HomeRecommendationService::sales).max().orElse(0);
		return products.stream()
				.map(product -> {
					double popularity = maxSales == 0 ? 0 : 15.0 * sales(product) / maxSales;
					double rating = ratingBonus(ratings.get(product.getId()));
					double penalty = (penalties.categories().contains(product.getCategoryId()) ? 10 : 0)
							+ (penalties.prices().contains(product.getId()) ? 8 : 0);
					return new Scored(product, Math.round(100 * (preferences.score(product.getCategoryId()) + popularity + rating - penalty)));
				})
				.sorted(Comparator.comparingLong(Scored::score).reversed()
						.thenComparing(Comparator.comparingInt((Scored item) -> sales(item.product())).reversed())
						.thenComparing(item -> item.product().getId(), Comparator.reverseOrder()))
				.map(Scored::product).toList();
	}

	/**
	 * 贝叶斯平滑后的评分加分：先用 5 条 4 分先验抑制少量评价的极端值，
	 * 再把 3.5~5.0 分映射到 0~10 分，低于 3.5 分产生最多 -10 的扣分。
	 */
	private static double ratingBonus(RatingSummary summary) {
		if (summary == null || summary.averageRating() == null || summary.reviewCount() == null || summary.reviewCount() <= 0) {
			return 0;
		}
		double count = summary.reviewCount();
		double weighted = (summary.averageRating() * count + RATING_PRIOR_SCORE * RATING_PRIOR_COUNT)
				/ (count + RATING_PRIOR_COUNT);
		double normalized = Math.max(-1, Math.min(1, (weighted - RATING_BASELINE) / RATING_SPAN));
		return RATING_MAX_BONUS * normalized;
	}

	private static int sales(Product product) {
		return product.getSales() == null ? 0 : Math.max(0, product.getSales());
	}

	record Restrictions(Set<Long> excluded, List<Feedback> personal) {}
	record Selection(Long id, RecommendationBasis basis, Double avgRating, Long reviewCount) {}
	private record Penalties(Set<Long> categories, Set<Long> prices) {}
	private record Scored(Product product, long score) {}

	private record Preferences(Map<Long, Double> purchases, Map<Long, Double> favorites, Map<Long, Double> browses,
	                           Map<Long, Tier> tiers) {
		/** 低复购分类只有购买记录、没有收藏或浏览时，不再作为偏好分类去取候选，避免买完耐用品后整页还是该分类 */
		Set<Long> categories() {
			return Stream.of(purchases, favorites, browses).flatMap(map -> map.keySet().stream())
					.filter(category -> !(tiers.getOrDefault(category, Tier.MEDIUM) == Tier.LOW
							&& purchases.containsKey(category)
							&& !favorites.containsKey(category)
							&& !browses.containsKey(category)))
					.collect(Collectors.toSet());
		}

		double score(Long category) {
			if (category == null) return 0;
			return 40 * purchases.getOrDefault(category, 0.0) + 25 * favorites.getOrDefault(category, 0.0)
					+ 20 * browses.getOrDefault(category, 0.0);
		}

		List<PreferenceSignal> signals(Long category) {
			var signals = new ArrayList<PreferenceSignal>();
			if (purchases.containsKey(category)) signals.add(PreferenceSignal.PURCHASE);
			if (favorites.containsKey(category)) signals.add(PreferenceSignal.FAVORITE);
			if (browses.containsKey(category)) signals.add(PreferenceSignal.BROWSE);
			return List.copyOf(signals);
		}
	}
}