package com.nex.nexmart.service.impl.product;

import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.vo.product.ProductPriceComparisonVO;
import com.nex.nexmart.model.vo.product.ProductPriceComparisonVO.ReferenceProduct;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.product.ProductService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
public class ProductPriceComparisonService {

	private static final int SAMPLE_LIMIT = 20;
	private static final int REFERENCE_LIMIT = 3;

	private final ProductService productService;
	private final PromotionService promotionService;

	public ProductPriceComparisonVO compare(Long productId) {
		Product current = productService.getById(productId);
		if (current == null || !ProductStatusConstant.LISTED.equals(current.getStatus())) {
			throw new BusinessException("商品不存在或已下架");
		}
		if (current.getPrice() == null) {
			throw new BusinessException("该商品暂无有效价格");
		}

		Long categoryId = current.getCategoryId();
		if (categoryId == null) {
			Promotion promotion = promotionService.getActivePromotion(productId, null, current.getPrice());
			return summarize(displayPrice(current, promotion), List.of());
		}

		List<Product> sample = productService.lambdaQuery()
				.eq(Product::getCategoryId, categoryId)
				.eq(Product::getStatus, ProductStatusConstant.LISTED)
				.gt(Product::getStock, 0)
				.ne(Product::getId, productId)
				.isNotNull(Product::getPrice)
				.orderByDesc(Product::getSales, Product::getId)
				.last("LIMIT " + SAMPLE_LIMIT)
				.list();

		List<Long> productIds = new ArrayList<>();
		productIds.add(productId);
		productIds.addAll(sample.stream().map(Product::getId).toList());
		List<Promotion> promotions = promotionService.getActivePromotionList(productIds, List.of(categoryId));
		BigDecimal currentPrice = displayPrice(current, promotionService.findBestPromotion(current, promotions));
		List<ReferenceProduct> references = sample.stream()
				.map(product -> new ReferenceProduct(product.getId(), product.getName(),
						displayPrice(product, promotionService.findBestPromotion(product, promotions))))
				.toList();
		return summarize(currentPrice, references);
	}

	private BigDecimal displayPrice(Product product, Promotion promotion) {
		BigDecimal discountedPrice = promotionService.calcDiscountedPrice(product.getPrice(), promotion);
		return discountedPrice == null ? product.getPrice() : discountedPrice;
	}

	static ProductPriceComparisonVO summarize(BigDecimal currentPrice, List<ReferenceProduct> sample) {
		int count = sample.size();
		if (count == 0) {
			return new ProductPriceComparisonVO(currentPrice, 0, null, null, null, null, List.of());
		}

		List<ReferenceProduct> sortedSample = sample.stream()
				.sorted(Comparator.comparing(ReferenceProduct::price).thenComparing(ReferenceProduct::id))
				.toList();
		BigDecimal median = sortedSample.get(count / 2).price();
		if (count % 2 == 0) {
			median = median.add(sortedSample.get(count / 2 - 1).price())
					.divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
		}
		List<ReferenceProduct> references = sortedSample.stream()
				.sorted(Comparator.comparing(product -> product.price().subtract(currentPrice).abs()))
				.limit(REFERENCE_LIMIT)
				.toList();
		return new ProductPriceComparisonVO(currentPrice, count, sortedSample.getFirst().price(), median,
				sortedSample.getLast().price(), currentPrice.subtract(median), references);
	}
}
