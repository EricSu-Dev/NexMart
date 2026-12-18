package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.vo.product.BrowseHistoryVO;
import com.nex.nexmart.service.intf.product.ProductBrowseHistoryService;
import com.nex.nexmart.service.intf.product.ProductFavoriteService;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.nex.nexmart.service.ai.AiPersonalProductSearchService.Source.FAVORITES;
import static com.nex.nexmart.service.ai.AiPersonalProductSearchService.Source.HISTORY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiPersonalProductSearchServiceTest {
	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void searchesHistoryWithTheCurrentUserAndAFullCalendarDay() {
		LocalDate day = LocalDate.of(2026, 4, 8);
		BrowseHistoryVO record = new BrowseHistoryVO();
		record.setProductId(81L);
		record.setName("蓝牙耳机");
		record.setViewedAt(day.atTime(23, 59, 59));
		var history = stub(ProductBrowseHistoryService.class, (instance, method, args) -> {
			assertEquals("getHistoryPage", method.getName());
			assertEquals(7L, args[0]);
			assertEquals("耳机", args[3]);
			assertEquals(day.atStartOfDay(), args[5]);
			assertEquals(day.plusDays(1).atStartOfDay(), args[6]);
			return PageResult.of(List.of(record), 1, 1, 12);
		});
		var service = new AiPersonalProductSearchService(
				model("浏览记录", """
						{"keyword":"耳机","fromDate":"2026-04-08","throughDate":"2026-04-08"}
						"""), history, null);

		var result = service.search(7L, HISTORY, "帮我找 2026 年 4 月 8 日看过的耳机");

		assertEquals(1, result.total());
		assertEquals(81L, result.items().getFirst().productId());
		assertEquals(record.getViewedAt(), result.items().getFirst().recordedAt());
	}

	@Test
	void returnsAnEmptyResultWhenTheUsersFavoritesDoNotMatch() {
		var favorites = stub(ProductFavoriteService.class, (instance, method, args) -> {
			assertEquals("getFavoritePage", method.getName());
			assertEquals(9L, args[0]);
			assertEquals("键盘", args[3]);
			assertNull(args[5]);
			assertNull(args[6]);
			return PageResult.of(List.of(), 0, 1, 12);
		});
		var service = new AiPersonalProductSearchService(model("收藏日期", """
				{"keyword":"键盘"}
				"""), null, favorites);

		var result = service.search(9L, FAVORITES, "我收藏的键盘在哪");

		assertEquals(0, result.total());
		assertTrue(result.items().isEmpty());
	}

	@Test
	void refusesModelOutputThatCouldRemoveConstraintsOrChooseAnotherUser() throws Exception {
		var empty = new AiPersonalProductSearchService(model("浏览记录", "{}"), null, null);
		assertEquals("请补充商品名称或大概日期",
				assertThrows(BusinessException.class, () -> empty.search(7L, HISTORY, "找一下")).getMessage());
		var service = new AiPersonalProductSearchService(null, null, null);
		LocalDate today = LocalDate.of(2026, 12, 10);
		assertThrows(IllegalArgumentException.class,
				() -> service.parseFilters(mapper.readTree("{\"keyword\":\"耳机\",\"userId\":1}"), today));
		assertThrows(IllegalArgumentException.class,
				() -> service.parseFilters(mapper.readTree("{\"fromDate\":\"2026-12-09\",\"throughDate\":\"2026-12-08\"}"), today));
	}

	@Test
	void validatesOptionalFiltersAndKeepsAccountAndSourceOutOfTheModel() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"键盘\",\"userId\":1,\"source\":\"HISTORY\"}",
				"{\"keyword\":\"键盘\",\"fromDate\":null}")) {
			var favorites = stub(ProductFavoriteService.class, (instance, method, args) -> {
				assertEquals("getFavoritePage", method.getName());
				assertEquals(9L, args[0]);
				assertEquals("键盘", args[3]);
				assertNull(args[5]);
				return PageResult.of(List.of(), 0, 1, 12);
			});
			var service = new AiPersonalProductSearchService(peer.client(), null, favorites);
			assertTrue(service.search(9L, FAVORITES, "收藏的键盘").items().isEmpty());
			peer.assertStructuredRequests(2);
		}
	}

	@Test
	void keepsTheExistingErrorWithoutRetryingAnInvalidDateRange() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"fromDate\":\"2026-04-09\",\"throughDate\":\"2026-04-08\"}")) {
			var service = new AiPersonalProductSearchService(peer.client(), null, null);
			assertEquals("AI 暂时无法解析查找条件，请重试或使用原有筛选",
					assertThrows(BusinessException.class, () -> service.search(7L, HISTORY, "找耳机")).getMessage());
			peer.assertStructuredRequests(1);
		}
	}

	@Test
	void mapperQueriesRetainOwnerAndApplyDateRangeOnlyWhenProvided() throws Exception {
		checkMapper("ProductBrowseHistoryMapper", "selectHistoryPage", "h", "viewed_at");
		checkMapper("ProductFavoriteMapper", "selectFavoritePage", "f", "created_at");
	}

	private void checkMapper(String mapperName, String method, String alias, String timeColumn) throws Exception {
		String path = "com/nex/nexmart/mapper/" + mapperName + ".xml";
		Configuration configuration = new Configuration();
		try (var xml = Resources.getResourceAsStream(path)) {
			new XMLMapperBuilder(xml, configuration, path, configuration.getSqlFragments()).parse();
		}
		var statement = configuration.getMappedStatement("com.nex.nexmart.mapper." + mapperName + "." + method);
		var filters = new HashMap<String, Object>(Map.of("userId", 7L, "keyword", "耳机"));
		assertEquals(List.of("userId", "keyword"), statement.getBoundSql(filters).getParameterMappings().stream()
				.map(parameter -> parameter.getProperty()).toList());
		filters.put("from", LocalDateTime.of(2026, 12, 9, 0, 0));
		filters.put("before", LocalDateTime.of(2026, 12, 10, 0, 0));
		String sql = statement.getBoundSql(filters).getSql();
		assertTrue(sql.contains("WHERE " + alias + ".user_id = ?"));
		assertTrue(sql.contains(alias + "." + timeColumn + " >= ?"));
		assertTrue(sql.contains(alias + "." + timeColumn + " < ?"));
	}

	private ChatClient model(String expectedScope, String json) {
		return ChatClient.create(prompt -> {
			assertTrue(prompt.getUserMessage().getText().contains(expectedScope));
			return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
		});
	}

	private <T> T stub(Class<T> type, InvocationHandler handler) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
	}
}
