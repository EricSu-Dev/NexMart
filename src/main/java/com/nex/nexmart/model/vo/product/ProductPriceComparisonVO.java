package com.nex.nexmart.model.vo.product;

import java.math.BigDecimal;
import java.util.List;

public record ProductPriceComparisonVO(BigDecimal currentPrice, int sampleSize, BigDecimal lowestPrice,
                                       BigDecimal medianPrice, BigDecimal highestPrice,
                                       BigDecimal differenceFromMedian, List<ReferenceProduct> references) {

	public record ReferenceProduct(Long id, String name, BigDecimal price) {}
}
