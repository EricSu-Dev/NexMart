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
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.product.Product;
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
	private static final RecommendationBasis POPULAR = new RecommendationBasis(RecommendationSource.POPULAR, List.of());

	private final ProductService productService;
	private final ProductMapper productMapper;
	private final OrderItemMapper orderItems;
	private final ProductFavoriteMapper favorites;
	private final ProductBrowseHistoryMapper browseHistory;
	private final HomeRecommendationFeedbackMapper feedback;
	private final PromotionService promotions;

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
		Set<Long> excluded = new HashSet<>(restrictions.excluded());
		excluded.addAll(purchased);

		// 每个行为商品和负反馈商品只批量取一次分类与价格。
		Set<Long> historyIds = Stream.concat(Stream.of(purchased, saved, viewed).flatMap(List::stream),
				restrictions.personal().stream().map(Feedback::productId)).collect(Collectors.toSet());
		Map<Long, Product> history = historyIds.isEmpty() ? Map.of() : productService.lambdaQuery()
				.select(Product::getId, Product::getCategoryId, Product::getPrice)
				.in(Product::getId, historyIds).list().stream().collect(Collectors.toMap(Product::getId, product -> product));

		var preferences = new Preferences(categoryStrength(purchased, history), categoryStrength(saved, history),
				categoryStrength(viewed, history));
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

		var penalties = penalties(restrictions.personal(), history, Stream.concat(preferred.stream(), popular.stream()).toList());
		var result = new ArrayList<Selection>();
		rank(preferred, preferences, penalties).stream().limit(limit).forEach(product -> {
			var signals = preferences.signals(product.getCategoryId());
			var source = signals.equals(List.of(PreferenceSignal.PURCHASE))
					? RecommendationSource.PURCHASE_HISTORY : RecommendationSource.PERSONALIZED;
			result.add(new Selection(product.getId(), new RecommendationBasis(source, signals)));
		});
		rank(popular, preferences, penalties).stream().limit(limit - result.size())
				.forEach(product -> result.add(new Selection(product.getId(), POPULAR)));
		return result;
	}

	private static Map<Long, Double> categoryStrength(List<Long> ids, Map<Long, Product> history) {
		Map<Long, Long> counts = ids.stream().distinct().map(history::get).filter(Objects::nonNull)
				.filter(product -> product.getCategoryId() != null)
				.collect(Collectors.groupingBy(Product::getCategoryId, Collectors.counting()));
		long max = counts.values().stream().mapToLong(Long::longValue).max().orElse(1);
		return counts.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue() / (double) max));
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

	private static List<Product> rank(List<Product> products, Preferences preferences, Penalties penalties) {
		int maxSales = products.stream().mapToInt(HomeRecommendationService::sales).max().orElse(0);
		return products.stream()
				.map(product -> {
					double popularity = maxSales == 0 ? 0 : 15.0 * sales(product) / maxSales;
					double penalty = (penalties.categories().contains(product.getCategoryId()) ? 10 : 0)
							+ (penalties.prices().contains(product.getId()) ? 8 : 0);
					return new Scored(product, Math.round(100 * (preferences.score(product.getCategoryId()) + popularity - penalty)));
				})
				.sorted(Comparator.comparingLong(Scored::score).reversed()
						.thenComparing(Comparator.comparingInt((Scored item) -> sales(item.product())).reversed())
						.thenComparing(item -> item.product().getId(), Comparator.reverseOrder()))
				.map(Scored::product).toList();
	}

	private static int sales(Product product) {
		return product.getSales() == null ? 0 : Math.max(0, product.getSales());
	}

	record Restrictions(Set<Long> excluded, List<Feedback> personal) {}
	record Selection(Long id, RecommendationBasis basis) {}
	private record Penalties(Set<Long> categories, Set<Long> prices) {}
	private record Scored(Product product, long score) {}

	private record Preferences(Map<Long, Double> purchases, Map<Long, Double> favorites, Map<Long, Double> browses) {
		Set<Long> categories() {
			return Stream.of(purchases, favorites, browses).flatMap(map -> map.keySet().stream()).collect(Collectors.toSet());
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
