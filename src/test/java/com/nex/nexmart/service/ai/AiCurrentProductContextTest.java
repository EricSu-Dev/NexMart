package com.nex.nexmart.service.ai;

import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiCurrentProductContextTest {
	@Test
	void describesPromotionalPriceAndUsesSpecStocksForVariantProducts() {
		Product product = productWithStock();
		product.setHasSpec(1);
		product.setDescription("商品介绍正文");
		ProductSpec black = new ProductSpec();
		black.setSpecName("黑色");
		black.setStock(3);
		ProductSpec white = new ProductSpec();
		white.setSpecName("白色");
		white.setStock(0);

		String context = AiContextService.formatCurrentProduct(product, List.of(black, white), BigDecimal.ZERO);

		assertTrue(context.contains("标价：49.90 元"));
		assertTrue(context.contains("当前促销价：0 元"));
		assertTrue(context.contains("规格总库存：3 件"));
		assertTrue(context.contains("白色：0 件"));
		assertTrue(context.contains("商品介绍正文"));
		assertFalse(context.contains("99 件"));
	}

	@Test
	void reportsSoldOutAndKeepsDescriptionTruncationOnCharacterBoundaries() {
		Product product = productWithStock();
		product.setStatus(ProductStatusConstant.SOLD_OUT);
		String prefix = "字".repeat(599) + "🛒";
		product.setDescription(prefix + "截断内容");

		String context = AiContextService.formatCurrentProduct(product, List.of(), null);

		assertTrue(context.contains("销售状态：已售空"));
		assertTrue(context.endsWith(prefix));
		assertFalse(context.contains("99 件"));
	}

	@Test
	void doesNotTreatMissingVariantDataAsZeroInventory() {
		Product product = productWithStock();
		product.setHasSpec(1);

		String context = AiContextService.formatCurrentProduct(product, List.of(), null);

		assertTrue(context.contains("规格库存：暂无可用数据"));
		assertFalse(context.contains("当前库存："));
	}

	private Product productWithStock() {
		Product product = new Product();
		product.setName("样品");
		product.setPrice(new BigDecimal("49.90"));
		product.setStatus(ProductStatusConstant.LISTED);
		product.setStock(99);
		return product;
	}
}
