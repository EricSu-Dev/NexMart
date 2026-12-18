package com.nex.nexmart.service.impl.product;

import com.nex.nexmart.model.vo.product.ProductPriceComparisonVO.ReferenceProduct;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProductPriceComparisonServiceTest {
	@Test
	void calculatesRoundedMedianAndReturnsClosestReferences() {
		var result = ProductPriceComparisonService.summarize(new BigDecimal("100.00"), List.of(
				reference(1L, "200.00"), reference(2L, "91.01"), reference(3L, "90.00"), reference(4L, "80.00")));

		assertEquals(4, result.sampleSize());
		assertEquals(new BigDecimal("80.00"), result.lowestPrice());
		assertEquals(new BigDecimal("90.51"), result.medianPrice());
		assertEquals(new BigDecimal("200.00"), result.highestPrice());
		assertEquals(new BigDecimal("9.49"), result.differenceFromMedian());
		assertEquals(List.of(2L, 3L, 4L), result.references().stream().map(ReferenceProduct::id).toList());
	}

	@Test
	void retainsFreePromotionalPricesAndReportsBelowMedian() {
		var result = ProductPriceComparisonService.summarize(BigDecimal.ZERO, List.of(
				reference(1L, "10.00"), reference(2L, "5.00"), reference(3L, "0.00")));

		assertEquals(new BigDecimal("5.00"), result.medianPrice());
		assertEquals(new BigDecimal("-5.00"), result.differenceFromMedian());
		assertEquals(new BigDecimal("0.00"), result.references().getFirst().price());
	}

	@Test
	void keepsCurrentPriceWhenNoReferenceProductsExist() {
		var result = ProductPriceComparisonService.summarize(BigDecimal.TEN, List.of());

		assertEquals(BigDecimal.TEN, result.currentPrice());
		assertEquals(0, result.sampleSize());
		assertNull(result.medianPrice());
		assertNull(result.differenceFromMedian());
		assertEquals(List.of(), result.references());
	}

	private ReferenceProduct reference(Long id, String price) {
		return new ReferenceProduct(id, "商品 " + id, new BigDecimal(price));
	}
}
