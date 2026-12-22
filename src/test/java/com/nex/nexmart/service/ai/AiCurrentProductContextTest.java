package com.nex.nexmart.service.ai;

import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.ProductSpecMapper;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.service.intf.PromotionService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

	@Test
	void attachedProductIncludesVerifiedPromotionNameRuleAndDeadline() {
		Product product = productWithStock();
		product.setId(11L);
		product.setCategoryId(7L);
		Promotion promotion = new Promotion();
		promotion.setName("测试满减");
		promotion.setType(1);
		promotion.setMinAmount(new BigDecimal("20"));
		promotion.setDiscountAmount(new BigDecimal("3"));
		promotion.setEndTime(LocalDateTime.of(2026, 12, 31, 23, 59));

		String context = context(product, promotion).queryCurrentProduct(11L);

		assertTrue(context.contains("商品名称：样品"), context);
		assertTrue(context.contains("标价：49.90 元"), context);
		assertTrue(context.contains("当前促销价：5.00 元"), context);
		assertTrue(context.contains("适用促销：测试满减（满 20 元减 3 元，有效期至 2026-12-31 23:59）"), context);
	}

	@Test
	void attachedProductStatesWhenNoApplicablePromotionIsFound() {
		Product product = productWithStock();
		product.setId(11L);

		String context = context(product, null).queryCurrentProduct(11L);

		assertTrue(context.contains("适用促销：暂无适用于当前商品的进行中促销活动"), context);
		assertFalse(context.contains("当前促销价"), context);
	}

	@Test
	void promotionLookupFailureKeepsProductFactsAndIsNotReportedAsNoPromotion() {
		Product product = productWithStock();
		product.setId(11L);

		String context = context(product, null, true).queryCurrentProduct(11L);

		assertTrue(context.contains("商品名称：样品"), context);
		assertTrue(context.contains("标价：49.90 元"), context);
		assertTrue(context.contains("适用促销：暂时无法核实当前促销活动"), context);
		assertFalse(context.contains("暂无适用于当前商品"), context);
		assertFalse(context.contains("当前促销价"), context);
	}

	@Test
	void discountPromotionCarriesThresholdAndDeadlineWhenConfigured() {
		Product product = productWithStock();
		product.setId(11L);
		Promotion promotion = new Promotion();
		promotion.setName("测试折扣");
		promotion.setType(2);
		promotion.setMinAmount(new BigDecimal("100"));
		promotion.setDiscountRate(new BigDecimal("0.85"));
		promotion.setEndTime(LocalDateTime.of(2026, 12, 31, 23, 59));

		assertEquals("测试折扣（满 100 元享 8.5 折，有效期至 2026-12-31 23:59）",
				AiContextService.formatPromotion(promotion));
		promotion.setMinAmount(BigDecimal.ZERO);
		assertEquals("测试折扣（8.5 折，有效期至 2026-12-31 23:59）",
				AiContextService.formatPromotion(promotion));
	}

	private AiContextService context(Product product, Promotion promotion) {
		return context(product, promotion, false);
	}

	private AiContextService context(Product product, Promotion promotion, boolean promotionFailure) {
		ProductMapper products = (ProductMapper) Proxy.newProxyInstance(ProductMapper.class.getClassLoader(),
				new Class<?>[]{ProductMapper.class}, (proxy, method, args) -> {
					assertEquals("selectById", method.getName());
					assertEquals(11L, args[0]);
					return product;
				});
		ProductSpecMapper specs = (ProductSpecMapper) Proxy.newProxyInstance(ProductSpecMapper.class.getClassLoader(),
				new Class<?>[]{ProductSpecMapper.class}, (proxy, method, args) -> List.of());
		PromotionService promotions = (PromotionService) Proxy.newProxyInstance(PromotionService.class.getClassLoader(),
				new Class<?>[]{PromotionService.class}, (proxy, method, args) -> switch (method.getName()) {
					case "getActivePromotion" -> {
						if (promotionFailure) throw new IllegalStateException("promotion unavailable");
						yield promotion;
					}
					case "calcDiscountedPrice" -> new BigDecimal("5.00");
					default -> throw new UnsupportedOperationException(method.getName());
				});
		return new AiContextService(products, specs, promotions, null, null, null, null, null, null);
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
