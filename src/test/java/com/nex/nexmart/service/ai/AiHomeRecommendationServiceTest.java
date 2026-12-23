package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.vo.coupon.CouponListVO;
import com.nex.nexmart.model.vo.product.BrowseHistoryVO;
import com.nex.nexmart.model.vo.product.FavoriteProductVO;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.coupon.CouponService;
import com.nex.nexmart.service.intf.home.HomeSectionService;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationSource;
import com.nex.nexmart.service.intf.home.HomeSectionService.Recommendations;
import com.nex.nexmart.service.intf.home.HomeSectionService.PreferenceSignal;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationBasis;
import com.nex.nexmart.service.intf.product.ProductBrowseHistoryService;
import com.nex.nexmart.service.intf.product.ProductFavoriteService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiHomeRecommendationServiceTest {
	@Test
	void describesTheMatchedCategoryWithoutPriceFacts() {
		ChatClient client = ChatClient.create(prompt -> {
			String input = prompt.getUserMessage().getText();
			assertTrue(input.contains("同属「耳机」分类"));
			assertFalse(input.contains("¥299"));
			assertFalse(input.contains("¥259"));
			assertFalse(input.contains("页面显示价格"));
			return new ChatResponse(List.of(new Generation(new AssistantMessage("可以看看这款耳机的可折叠设计。"))));
		});

		var reason = service(RecommendationSource.PURCHASE_HISTORY, client).explain(7L, 91L, true);

		assertEquals(RecommendationSource.PURCHASE_HISTORY, reason.source());
		assertTrue(reason.facts().getFirst().contains("近期已完成购买"));
		assertEquals("可以看看这款耳机的可折叠设计。", reason.explanation());
	}

	@Test
	void retainsTrueSourcesWhenAiIsUnavailable() {
		ChatClient client = ChatClient.create(prompt -> { throw new IllegalStateException("offline"); });
		var popular = service(RecommendationSource.POPULAR, client).explain(7L, 91L, true);
		var manual = service(RecommendationSource.MANUAL, client).explain(7L, 91L, true);

		assertTrue(popular.facts().getFirst().contains("热门推荐"));
		assertFalse(popular.facts().getFirst().contains("购买"));
		assertEquals("这款商品由商城选入首页推荐位。", manual.facts().getFirst());
		assertNull(popular.explanation());
		assertNull(manual.explanation());
	}

	@Test
	void rejectsProductsOutsideTheCurrentAccountsRecommendationList() {
		var service = service(RecommendationSource.PURCHASE_HISTORY, null);

		assertThrows(BusinessException.class, () -> service.explain(7L, 92L, false));
	}

	@Test
	void providesTheInitialReasonWithoutCallingAi() {
		ChatClient failIfCalled = ChatClient.create(prompt -> { throw new AssertionError("Unexpected model call"); });
		var reason = service(RecommendationSource.PURCHASE_HISTORY, failIfCalled).explain(7L, 91L, false);

		assertTrue(reason.facts().getFirst().contains("同属「耳机」分类"));
		assertTrue(reason.facts().stream().noneMatch(fact -> fact.contains("有货")));
		assertNull(reason.explanation());
	}

	@Test
	void lowZeroNegativeAndMissingSalesAreNotFactsOrSellingPoints() {
		for (Integer sales : java.util.Arrays.asList(1, 19, 0, -3, null)) {
			ChatClient client = ChatClient.create(prompt -> {
				String system = prompt.getSystemMessage().getText();
				String input = prompt.getUserMessage().getText();
				assertTrue(system.contains("facts 未列出的销量"), system);
				assertTrue(system.contains("不得据此说畅销"), system);
				assertFalse(input.contains("站内已售"), input);
				assertFalse(input.contains("畅销"), input);
				return new ChatResponse(List.of(new Generation(new AssistantMessage("可结合价格和库存判断。"))));
			});

			var reason = service(RecommendationSource.PURCHASE_HISTORY, client, sales).explain(7L, 91L, true);

			assertTrue(reason.facts().stream().noneMatch(fact -> fact.contains("已售")), reason.facts().toString());
			assertEquals("可结合价格和库存判断。", reason.explanation());
		}
	}

	@Test
	void positiveSalesRemainsAVerifiableFact() {
		ChatClient client = ChatClient.create(prompt -> {
			assertTrue(prompt.getUserMessage().getText().contains("站内已售 38 件"));
			return new ChatResponse(List.of(new Generation(new AssistantMessage("站内已售 38 件可作为参考。"))));
		});

		var reason = service(RecommendationSource.PURCHASE_HISTORY, client, 38).explain(7L, 91L, true);

		assertTrue(reason.facts().contains("站内已售 38 件。"));
	}

	@Test
	void keepsDetailedAdviceAndPromptRequiresConcreteComparison() {
		String detailed = "这款耳机与您收藏和浏览过的数码商品同属一个分类，站内评分较高且已有一定销量。商品描述显示它采用轻盈半入耳设计，支持蓝牙5.3、40小时续航与快充，适合通勤、学习和运动。建议到详情页核对耳机单次续航与充电盒总续航的区别，再与同分类其他耳机比较佩戴方式和价格。";
		ChatClient client = ChatClient.create(prompt -> {
			String system = prompt.getSystemMessage().getText();
			assertTrue(system.contains("3～4 句"), system);
			assertTrue(system.contains("商品描述显示"), system);
			assertTrue(system.contains("具体、可执行的对比或核对建议"), system);
			return new ChatResponse(List.of(new Generation(new AssistantMessage(detailed))));
		});

		var reason = service(RecommendationSource.PERSONALIZED, client).explain(7L, 91L, true);

		assertEquals(detailed, reason.explanation());
	}

	@Test
	void mentionsPromotionAndClaimableProductCouponWithoutPriceOrLowSales() {
		ProductVO product = ProductVO.builder().id(91L).categoryId(1L).name("轻便头戴耳机").description("耳罩可折叠。").categoryName("数码电子")
				.price(new BigDecimal("299")).discountedPrice(new BigDecimal("259")).stock(2).sales(2)
				.avgRating(4.8).reviewCount(4L).promotionName("双旦暖冬·耳机9折").build();
		Promotion promotion = new Promotion();
		promotion.setName("双旦暖冬·耳机9折");
		promotion.setType(2);
		promotion.setDiscountRate(new BigDecimal("0.9"));
		promotion.setEndTime(LocalDateTime.of(2027, 1, 1, 0, 0));
		CouponListVO own = coupon(41L, "耳机专享85折券", 3, 91L, 2, new BigDecimal("0.85"), null, true);
		CouponListVO otherProduct = coupon(42L, "其它商品券", 3, 92L, 2, new BigDecimal("0.85"), null, true);
		CouponListVO category = coupon(43L, "耳机分类券", 2, 1L, 2, new BigDecimal("0.85"), null, true);
		CouponListVO notReceivable = coupon(44L, "已领完耳机券", 3, 91L, 3, null, new BigDecimal("3"), false);
		ChatClient client = ChatClient.create(prompt -> {
			String system = prompt.getSystemMessage().getText();
			String input = prompt.getUserMessage().getText();
			assertTrue(system.contains("领券中心"), system);
			assertTrue(system.contains("不要主动报出页面价格"), system);
			assertTrue(input.contains("这款商品正在参加促销活动：双旦暖冬·耳机9折（9 折，有效期至 2027-01-01 00:00）"), input);
			assertTrue(input.contains("耳机专享85折券（8.5 折，2027-07-01 23:59 前可领，领后 30 天内有效）"), input);
			assertFalse(input.contains("其它商品券"), input);
			assertFalse(input.contains("耳机分类券"), input);
			assertFalse(input.contains("已领完耳机券"), input);
			assertTrue(input.contains("站内评分 4.8 分（共 4 条评价）"), input);
			assertFalse(input.contains("¥259"), input);
			assertFalse(input.contains("¥299"), input);
			assertFalse(input.contains("页面显示价格"), input);
			assertFalse(input.contains("站内已售"), input);
			return new ChatResponse(List.of(new Generation(new AssistantMessage("这款耳机正在参加促销，另有商品券可领，站内评分 4.8 分。"))));
		});
		var evidence = evidence(promotion, List.of(own, otherProduct, category, notReceivable), List.of(), List.of());

		var reason = service(RecommendationSource.PERSONALIZED, client, product, List.of(), evidence).explain(7L, 91L, true);

		assertTrue(reason.facts().contains("这款商品正在参加促销活动：双旦暖冬·耳机9折（9 折，有效期至 2027-01-01 00:00）。"), reason.facts().toString());
		assertTrue(reason.facts().contains("领券中心有仅适用于这款商品的商品券可领取：耳机专享85折券（8.5 折，2027-07-01 23:59 前可领，领后 30 天内有效）。"), reason.facts().toString());
		assertTrue(reason.facts().stream().noneMatch(fact -> fact.contains("页面显示价格") || fact.contains("站内已售")), reason.facts().toString());
	}

	@Test
	void usesSpecificFavoriteAndBrowseProductsInFacts() {
		ProductVO product = ProductVO.builder().id(91L).categoryId(1L).name("轻便头戴耳机").description("耳罩可折叠。").categoryName("数码电子")
				.price(new BigDecimal("299")).stock(2).sales(2).build();
		FavoriteProductVO currentFavorite = favorite(91L, "轻便头戴耳机");
		FavoriteProductVO otherFavorite = favorite(92L, "蓝牙音箱");
		BrowseHistoryVO currentBrowse = browse(91L, "轻便头戴耳机");
		BrowseHistoryVO otherBrowse = browse(93L, "智能手表");
		ChatClient client = ChatClient.create(prompt -> {
			String input = prompt.getUserMessage().getText();
			assertTrue(input.contains("你当前收藏了这款商品"), input);
			assertTrue(input.contains("包括「蓝牙音箱」"), input);
			assertTrue(input.contains("你最近 30 天浏览过这款商品"), input);
			assertTrue(input.contains("包括「智能手表」"), input);
			return new ChatResponse(List.of(new Generation(new AssistantMessage("可以结合你收藏和浏览过的同类商品来看。"))));
		});
		var evidence = evidence(null, List.of(), List.of(currentFavorite, otherFavorite), List.of(currentBrowse, otherBrowse));
		var basis = new RecommendationBasis(RecommendationSource.PERSONALIZED,
				List.of(PreferenceSignal.FAVORITE, PreferenceSignal.BROWSE), false, 0, 2, 2);

		var reason = service(RecommendationSource.PERSONALIZED, client, product, basis, evidence).explain(7L, 91L, true);

		assertTrue(reason.facts().contains("你当前收藏了这款商品。"), reason.facts().toString());
		assertTrue(reason.facts().contains("你当前收藏了 2 件「数码电子」分类的商品，包括「蓝牙音箱」。"), reason.facts().toString());
		assertTrue(reason.facts().contains("你最近 30 天浏览过这款商品。"), reason.facts().toString());
		assertTrue(reason.facts().contains("最近 30 天你浏览过 2 件「数码电子」分类的商品，包括「智能手表」。"), reason.facts().toString());
		assertTrue(reason.facts().stream().noneMatch(fact -> fact.contains("页面显示价格") || fact.contains("站内已售")), reason.facts().toString());
	}

	private CouponListVO coupon(Long id, String name, Integer scope, Long scopeId, Integer discountType,
	                           BigDecimal discountRate, BigDecimal discountAmount, boolean receivable) {
		CouponListVO coupon = new CouponListVO();
		coupon.setId(id);
		coupon.setName(name);
		coupon.setScope(scope);
		coupon.setScopeId(scopeId);
		coupon.setDiscountType(discountType);
		coupon.setDiscountRate(discountRate);
		coupon.setDiscountAmount(discountAmount);
		coupon.setReceivable(receivable);
		coupon.setReceiveEnd(LocalDateTime.of(2027, 7, 1, 23, 59));
		coupon.setValidDays(30);
		return coupon;
	}

	private FavoriteProductVO favorite(Long productId, String name) {
		FavoriteProductVO item = new FavoriteProductVO();
		item.setProductId(productId);
		item.setName(name);
		return item;
	}

	private BrowseHistoryVO browse(Long productId, String name) {
		BrowseHistoryVO item = new BrowseHistoryVO();
		item.setProductId(productId);
		item.setName(name);
		return item;
	}

	private AiHomeRecommendationService service(RecommendationSource source, ChatClient client) {
		return service(source, client, 38);
	}

	private AiHomeRecommendationService service(RecommendationSource source, ChatClient client, Integer sales) {
		ProductVO product = ProductVO.builder().id(91L).name("轻便头戴耳机").description("耳罩可折叠。").categoryName("耳机")
				.price(new BigDecimal("299")).discountedPrice(new BigDecimal("259")).stock(2).sales(sales).build();
		return service(source, client, product, List.of());
	}

	private AiHomeRecommendationService service(RecommendationSource source, ChatClient client, ProductVO product, List<CouponListVO> coupons) {
		return service(source, client, product, List.of(), evidence(null, coupons, List.of(), List.of()));
	}

	private AiHomeRecommendationService service(RecommendationSource source, ChatClient client, ProductVO product,
	                                           List<CouponListVO> coupons, AiHomeRecommendationEvidence evidence) {
		var signals = source == RecommendationSource.PURCHASE_HISTORY ? List.of(PreferenceSignal.PURCHASE) : List.<PreferenceSignal>of();
		return service(source, client, product, new RecommendationBasis(source, signals), evidence);
	}

	private AiHomeRecommendationService service(RecommendationSource source, ChatClient client, ProductVO product,
	                                           RecommendationBasis basis, AiHomeRecommendationEvidence evidence) {
		var section = (HomeSectionService) Proxy.newProxyInstance(HomeSectionService.class.getClassLoader(),
				new Class<?>[]{HomeSectionService.class}, (proxy, method, args) -> {
					assertEquals("getRecommendations", method.getName());
					assertEquals(7L, args[0]);
					return new Recommendations(List.of(product), Map.of(product.getId(), basis));
				});
		return new AiHomeRecommendationService(section, client, new ObjectMapper(),
				new com.nex.nexmart.service.impl.home.CategoryRepurchasePolicy(), evidence);
	}

	private AiHomeRecommendationEvidence evidence(Promotion promotion, List<CouponListVO> coupons,
	                                             List<FavoriteProductVO> favorites, List<BrowseHistoryVO> history) {
		PromotionService promotionService = (PromotionService) Proxy.newProxyInstance(PromotionService.class.getClassLoader(),
				new Class<?>[]{PromotionService.class}, (proxy, method, args) -> {
					if ("getActivePromotion".equals(method.getName())) return promotion;
					return null;
				});
		CouponService couponService = (CouponService) Proxy.newProxyInstance(CouponService.class.getClassLoader(),
				new Class<?>[]{CouponService.class}, (proxy, method, args) -> {
					if ("getAvailableCoupons".equals(method.getName())) return coupons;
					return null;
				});
		ProductFavoriteService favoriteService = (ProductFavoriteService) Proxy.newProxyInstance(ProductFavoriteService.class.getClassLoader(),
				new Class<?>[]{ProductFavoriteService.class}, (proxy, method, args) -> {
					if ("getFavoritePage".equals(method.getName())) return PageResult.of(favorites, favorites.size(), 1, 3);
					return null;
				});
		ProductBrowseHistoryService historyService = (ProductBrowseHistoryService) Proxy.newProxyInstance(ProductBrowseHistoryService.class.getClassLoader(),
				new Class<?>[]{ProductBrowseHistoryService.class}, (proxy, method, args) -> {
					if ("getHistoryPage".equals(method.getName())) return PageResult.of(history, history.size(), 1, 3);
					return null;
				});
		return new AiHomeRecommendationEvidence(promotionService, couponService, favoriteService, historyService);
	}
}
