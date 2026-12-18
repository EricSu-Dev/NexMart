package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.service.intf.CategoryService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiProductSearchServiceTest {
	private final ObjectMapper mapper = new ObjectMapper();
	private final AiProductSearchService.Filters previous = new AiProductSearchService.Filters(
			"小米", 3L, null, new BigDecimal("3000"), true, "price", "asc");

	@Test
	void appliesBudgetDeltaAndRetainsOtherFilters() throws Exception {
		var filters = AiProductSearchService.merge(mapper.readTree("{\"maxPriceDelta\":-500}"), previous, Set.of(3L));

		assertEquals(new BigDecimal("2500"), filters.maxPrice());
		assertEquals("小米", filters.keyword());
		assertEquals(3L, filters.categoryId());
		assertEquals("price", filters.sortBy());
		assertTrue(filters.inStock());
	}

	@Test
	void clearsOnlyTheExplicitlyRemovedFilter() throws Exception {
		var filters = AiProductSearchService.merge(mapper.readTree("{\"keyword\":null}"), previous, Set.of(3L));

		assertNull(filters.keyword());
		assertEquals(previous.maxPrice(), filters.maxPrice());
	}

	@Test
	void rejectsBudgetDeltaWithoutAStartingBudgetAndInvalidCategory() throws Exception {
		var empty = new AiProductSearchService.Filters(null, null, null, null, false, null, null);
		var delta = mapper.readTree("{\"maxPriceDelta\":-500}");
		var unknown = mapper.readTree("{\"categoryId\":99}");
		var impossible = mapper.readTree("{\"minPrice\":4000}");
		assertThrows(BusinessException.class, () -> AiProductSearchService.merge(delta, empty, Set.of(3L)));
		assertThrows(BusinessException.class, () -> AiProductSearchService.merge(unknown, previous, Set.of(3L)));
		assertThrows(BusinessException.class, () -> AiProductSearchService.merge(impossible, previous, Set.of(3L)));
	}

	@Test
	void structuredFollowUpsAdjustThenRemoveBudgetWithoutLosingOtherFilters() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"小米\",\"categoryId\":3,\"maxPrice\":3000,\"inStock\":true,\"sortBy\":\"price\",\"sortOrder\":\"asc\"}",
				"{\"maxPriceDelta\":-500}", "{\"maxPrice\":null}")) {
			var service = service(peer.client());
			String question = "3000 元以内的手机\n小米 {型号}，有货，价格从低到高";
			var first = service.interpret(question, null);
			assertEquals(previous, first.filters());
			assertEquals("手机", first.categoryName());
			assertTrue(peer.requests.getFirst().path("messages").get(1).path("content").asText().endsWith(question));
			var lower = service.interpret("预算再降 500", first.filters());
			assertEquals(new BigDecimal("2500"), lower.filters().maxPrice());
			var cleared = service.interpret("取消预算限制", lower.filters());
			assertEquals(new AiProductSearchService.Filters("小米", 3L, null, null, true, "price", "asc"),
					cleared.filters());
			peer.assertStructuredRequests(3);
		}
	}

	@Test
	void validShapesWithUnknownCategoriesOrConflictingBudgetsDoNotRetry() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"categoryId\":99}",
				"{\"maxPrice\":2000,\"maxPriceDelta\":-500}", "{}")) {
			var service = service(peer.client());
			for (String question : List.of("换个分类", "降低预算")) {
				assertEquals("AI 返回的搜索条件无效，请换一种说法",
						assertThrows(BusinessException.class, () -> service.interpret(question, previous)).getMessage());
			}
			assertEquals("请补充要找的商品、预算或库存要求",
					assertThrows(BusinessException.class, () -> service.interpret("看看", previous)).getMessage());
			peer.assertStructuredRequests(3);
		}
	}

	private AiProductSearchService service(ChatClient client) {
		Category category = new Category();
		category.setId(3L);
		category.setName("手机");
		var categories = (CategoryService) Proxy.newProxyInstance(CategoryService.class.getClassLoader(),
				new Class<?>[]{CategoryService.class}, (proxy, method, args) -> {
					assertEquals("selectList", method.getName());
					assertEquals(UserRoleConstants.ROLE_USER, args[0]);
					return List.of(category);
				});
		return new AiProductSearchService(client, mapper, categories, null);
	}
}
