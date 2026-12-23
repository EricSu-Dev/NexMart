package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.ai.AiProductSearchService.Filters;
import com.nex.nexmart.service.intf.product.ProductService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiSearchRecommendationServiceTest {
	private static final Filters FILTERS = new Filters("耳机", null, null, new BigDecimal("500"), false, "sales", "desc");
	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void recommendsOnlyVisibleInStockResultsAndVerifiesTheQuote() {
		List<ProductVO> reloadedPage = List.of(product(10L, "降噪耳机", 2), product(20L, "运动耳机", 0),
				product(30L, "其他耳机", 2), product(40L, "头戴耳机", 3));
		ChatClient model = ChatClient.create(prompt -> {
			String input = prompt.getUserMessage().getText();
			assertTrue(input.contains("降噪耳机"));
			assertTrue(input.contains("头戴耳机"));
			assertFalse(input.contains("运动耳机"));
			assertFalse(input.contains("其他耳机"));
			return reply("""
					{"picks":[{"number":99},{"number":2,"quote":"支持水下使用"},
					{"number":1,"quote":"适合日常通勤"},{"number":2}]}
					""");
		});

		var result = service(reloadedPage, model).recommend(FILTERS, 2, 12, List.of(10L, 20L, 40L), "通勤耳机，五百以内");

		assertEquals(List.of(40L, 10L), result.picks().stream().map(AiSearchRecommendationService.Pick::productId).toList());
		assertNull(result.picks().get(0).descriptionQuote());
		assertEquals("适合日常通勤", result.picks().get(1).descriptionQuote());
		assertEquals(new BigDecimal("329"), result.picks().get(1).price());
		assertTrue(result.picks().get(1).facts().contains("当前价格 ¥329，在 ¥500 预算内"));
		assertTrue(result.picks().get(1).facts().contains("已售 12"));
	}

	@Test
	void keepsCurrentSortWhenTheModelReturnsNoUsablePicks() {
		List<ProductVO> products = List.of(product(100L, "甲耳机", 1), product(200L, "乙耳机", 1),
				product(300L, "丙耳机", 1), product(400L, "丁耳机", 1));
		ChatClient model = ChatClient.create(prompt -> reply("""
				{"picks":[{"number":99},{"number":"1"}]}
				"""));

		var result = service(products, model)
				.recommend(FILTERS, 2, 12, List.of(100L, 200L, 300L, 400L), "畅销的耳机");

		assertEquals(List.of(100L, 200L, 300L), result.picks().stream().map(AiSearchRecommendationService.Pick::productId).toList());
		assertTrue(result.notice().contains("按当前搜索排序展示"));
	}

	@Test
	void skipsTheModelIfThePageNoLongerHasAnyMatchingInStockProduct() {
		var result = service(List.of(product(1L, "售罄耳机", 0), product(2L, "有货耳机", 5)), null)
				.recommend(FILTERS, 2, 12, List.of(1L, 99L), "耳机");

		assertTrue(result.picks().isEmpty());
		assertTrue(result.notice().contains("当前页没有"));
	}

	@Test
	void acceptsMissingQuoteAndUsesTheCurrentSortForEmptyPicks() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"picks\":[{\"number\":2}]}", "{\"picks\":[]}")) {
			var service = service(List.of(product(10L, "甲耳机", 1), product(20L, "乙耳机", 1)), peer.client());
			var selected = service.recommend(FILTERS, 2, 12, List.of(10L, 20L), "耳机");
			peer.assertStructuredRequests(1);
			assertEquals(20L, selected.picks().getFirst().productId());
			assertNull(selected.picks().getFirst().descriptionQuote());
			assertNull(selected.notice());
			var fallback = service.recommend(FILTERS, 2, 12, List.of(10L, 20L), "耳机");
			peer.assertStructuredRequests(2);
			assertEquals(List.of(10L, 20L), fallback.picks().stream().map(AiSearchRecommendationService.Pick::productId).toList());
			assertTrue(fallback.notice().contains("按当前搜索排序展示"));
		}
	}

	@Test
	void promptForbidsClaimingUnsatisfiedRequirementsWereApplied() {
		java.util.concurrent.atomic.AtomicReference<String> system = new java.util.concurrent.atomic.AtomicReference<>();
		ChatClient model = ChatClient.create(prompt -> {
			system.set(prompt.getSystemMessage().getText());
			return reply("{\"picks\":[]}");
		});
		service(List.of(product(10L, "甲耳机", 1), product(20L, "乙耳机", 1)), model)
				.recommend(FILTERS, 2, 12, List.of(10L, 20L), "黑色耳机");
		assertTrue(system.get().contains("不能视为已满足"));
		assertTrue(system.get().contains("也不要声称已按这些要求筛选"));
	}

	private AiSearchRecommendationService service(List<ProductVO> products, ChatClient model) {
		var catalog = (ProductService) Proxy.newProxyInstance(ProductService.class.getClassLoader(),
				new Class<?>[]{ProductService.class}, (proxy, method, args) -> {
					assertEquals("pageProductsByPromotionPrice", method.getName());
					assertEquals(2L, args[0]);
					assertEquals(12L, args[1]);
					assertEquals(FILTERS.keyword(), args[2]);
					assertEquals(FILTERS.maxPrice(), args[5]);
					assertEquals(FILTERS.sortBy(), args[6]);
					assertEquals(FILTERS.sortOrder(), args[7]);
					assertEquals(FILTERS.inStock(), args[8]);
					return PageResult.of(products, 24, 2, 12);
				});
		return new AiSearchRecommendationService(new AiProductSearchService(null, mapper, null, null), catalog, model, mapper);
	}

	private ProductVO product(Long id, String name, int stock) {
		return ProductVO.builder().id(id).name(name).price(new BigDecimal("329")).stock(stock)
				.description("适合日常通勤，采用可折叠设计。").sales(12).build();
	}

	private ChatResponse reply(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}
}
