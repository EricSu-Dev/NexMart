package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.service.intf.CategoryService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 隔离离线验证：校验实际发给模型的系统提示词、用户输入拼装、合并逻辑和本地快照候选差异。
 * 模型响应由本地 HTTP 替身返回，不代表真实模型遵循度，也不调用付费模型。
 */
class AiProductSearchPromptOfflineTest {
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Map<Long, String> CATEGORIES = categories(
			9L, "新鲜水果", 1L, "数码电子", 7L, "食品零食", 14L, "奶乳专区");
	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void promptUsesRuntimeCategoryIdsAndSkipsMissingCategoryExamples() {
		String prompt = AiProductSearchService.buildPrompt(CATEGORIES);
		assertTrue(prompt.contains("\"keyword\":\"菠萝\",\"categoryId\":9"));
		assertTrue(prompt.contains("\"categoryId\":9}"));
		assertTrue(prompt.contains("\"keyword\":\"酸奶\",\"categoryId\":null"));
		assertTrue(prompt.contains("\"keyword\":\"iPhone\",\"categoryId\":1"));
		assertTrue(prompt.contains("\"keyword\":\"辣\",\"categoryId\":7"));
		assertTrue(prompt.contains("“番茄味薯片”保留“番茄”"));
		assertTrue(prompt.contains("不要给只有英文品牌或型号的名称强加“手机”"));
		assertTrue(prompt.contains("“小米手环”整体保留"));
		assertTrue(prompt.contains("inStock=false"));
		assertFalse(prompt.contains("categoryId\":91"));
		assertTrue(prompt.length() < 2400, "prompt should stay compact, was " + prompt.length());
		assertAllCategoryIdsComeFromRuntimeMapping(prompt, Set.of(9L, 1L, 7L));

		String changed = AiProductSearchService.buildPrompt(categories(
				777L, "新鲜水果", 778L, "数码电子", 779L, "食品零食"));
		assertTrue(changed.contains("\"keyword\":\"菠萝\",\"categoryId\":777"));
		assertTrue(changed.contains("\"keyword\":\"iPhone\",\"categoryId\":778"));
		assertTrue(changed.contains("\"keyword\":\"辣\",\"categoryId\":779"));
		assertEquals(Set.of(777L, 778L, 779L), categoryIdsIn(changed));

		String missing = AiProductSearchService.buildPrompt(Map.of(3L, "手机"));
		assertFalse(missing.contains("新鲜水果"));
		assertFalse(missing.contains("数码电子"));
		assertFalse(missing.contains("食品零食"));
		assertTrue(missing.contains("“想买个苹果手机” → {\"keyword\":\"iPhone\"}"));
		assertFalse(Pattern.compile("\"categoryId\":\\d").matcher(missing).find());
		assertTrue(missing.contains("“我想吃菠萝” → {\"keyword\":\"菠萝\"}"));
	}

	@Test
	void requestAssemblySerializesEmptyPreviousAndReproducesTwoLegalParseOutcomes() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"categoryId\":9}",
				"{\"keyword\":\"菠萝\",\"categoryId\":9}")) {
			var service = service(peer.client(), CATEGORIES);
			var categoryOnly = service.interpret("我想吃菠萝", null);
			var specific = service.interpret("我想吃菠萝", null);

			assertEquals(new AiProductSearchService.Filters(null, 9L, null, null, false, null, null),
					categoryOnly.filters());
			assertEquals("新鲜水果", categoryOnly.categoryName());
			assertEquals(new AiProductSearchService.Filters("菠萝", 9L, null, null, false, null, null),
					specific.filters());
			assertEquals(2, peer.requests.size());

			String expectedPrompt = AiProductSearchService.buildPrompt(CATEGORIES);
			for (JsonNode request : peer.requests) {
				assertEquals("deepseek-chat", request.path("model").asText());
				assertFalse(request.has("temperature"));
				assertFalse(request.has("top_p"));
				String system = request.path("messages").get(0).path("content").asText();
				assertTrue(system.startsWith(expectedPrompt));
				assertTrue(system.contains("\"$schema\""));
				assertFalse(system.contains("分类已能表示商品类型时，keyword 只保留额外的品牌、型号等限制"));
				String user = request.path("messages").get(1).path("content").asText();
				assertTrue(user.contains("已有条件：{\"keyword\":null,\"categoryId\":null,\"minPrice\":null,"
						+ "\"maxPrice\":null,\"inStock\":false,\"sortBy\":null,\"sortOrder\":null}"), user);
				assertTrue(user.contains("\"9\":\"新鲜水果\""));
				assertTrue(user.endsWith("\n用户本轮需求：我想吃菠萝"));
			}

			var fruits = loadFruitSnapshot();
			assertTrue(fruits.stream().allMatch(product -> product.stock() > 0));
			assertEquals(20, search(fruits, categoryOnly.filters()).size());
			assertEquals(List.of(118L), search(fruits, specific.filters()));
			assertEquals(List.of(118L), search(fruits, new AiProductSearchService.Filters(
					"菠萝", 9L, null, null, false, null, null)));
		}
	}

	@Test
	void legacyPromptBaselineReplaysThroughSameStructuredOutputUnderSameRequestConditions() throws Exception {
		String legacyPrompt = new String(getClass().getResourceAsStream(
				"/ai-search/prompt-baseline-1f5a575.txt").readAllBytes(), StandardCharsets.UTF_8);
		assertTrue(legacyPrompt.contains("分类已能表示商品类型时，keyword 只保留额外的品牌、型号等限制，没有就省略"));
		assertFalse(AiProductSearchService.buildPrompt(Map.of(9L, "新鲜水果")).contains(
				"分类已能表示商品类型时，keyword 只保留额外的品牌、型号等限制，没有就省略"));

		var modelPatchType = Class.forName("com.nex.nexmart.service.ai.AiProductSearchService$ModelPatch");
		var legacyOutput = new AiStructuredOutput(modelPatchType);
		String input = "在售分类（ID 到名称）：{\"9\":\"新鲜水果\"}\n已有条件："
				+ mapper.writeValueAsString(new AiProductSearchService.Filters(null, null, null, null, false, null, null))
				+ "\n用户本轮需求：我想吃菠萝";
		try (var peer = new StructuredOutputPeer("{\"categoryId\":9}", "{\"keyword\":\"菠萝\",\"categoryId\":9}")) {
			JsonNode legacyPatch = legacyOutput.call(peer.client(), legacyPrompt, input);
			var service = service(peer.client(), Map.of(9L, "新鲜水果"));
			var current = service.interpret("我想吃菠萝", null);

			var legacyFilters = AiProductSearchService.merge(legacyPatch, new AiProductSearchService.Filters(
					null, null, null, null, false, null, null), Set.of(9L));
			assertEquals(new AiProductSearchService.Filters(null, 9L, null, null, false, null, null), legacyFilters);
			assertEquals("菠萝", current.filters().keyword());
			assertEquals(2, peer.requests.size());
			JsonNode legacyRequest = peer.requests.get(0);
			JsonNode currentRequest = peer.requests.get(1);
			assertEquals(legacyRequest.path("model"), currentRequest.path("model"));
			assertEquals(legacyRequest.path("messages").get(1), currentRequest.path("messages").get(1));
			assertTrue(legacyRequest.path("messages").get(0).path("content").asText().startsWith(legacyPrompt));
			assertTrue(currentRequest.path("messages").get(0).path("content").asText()
					.startsWith(AiProductSearchService.buildPrompt(Map.of(9L, "新鲜水果"))));
			assertFalse(legacyRequest.has("temperature"));
			assertFalse(currentRequest.has("temperature"));

			var fruits = loadFruitSnapshot();
			assertEquals(20, search(fruits, legacyFilters).size());
			assertEquals(List.of(118L), search(fruits, current.filters()));
		}
	}

	@Test
	void appleFruitAndApplePhoneAreSeparatedInPromptAndMergedFilters() throws Exception {
		String prompt = AiProductSearchService.buildPrompt(CATEGORIES);
		assertTrue(prompt.contains("“想买个苹果手机” → {\"keyword\":\"iPhone\",\"categoryId\":1}"));
		assertTrue(prompt.contains("“想买点苹果吃” → {\"keyword\":\"苹果\"}"));
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"苹果\"}",
				"{\"keyword\":\"iPhone\",\"categoryId\":1}")) {
			var service = service(peer.client(), CATEGORIES);
			var fruit = service.interpret("想买点苹果吃", null);
			var phone = service.interpret("想买个苹果手机", null);
			assertEquals(new AiProductSearchService.Filters("苹果", null, null, null, false, null, null), fruit.filters());
			assertEquals(new AiProductSearchService.Filters("iPhone", 1L, null, null, false, null, null),
					phone.filters());
			assertEquals(List.of(9L, 13L, 123L, 134L), search(loadFruitSnapshot(), fruit.filters()));
			assertEquals(List.of(), search(loadFruitSnapshot(), phone.filters()));
			for (JsonNode request : peer.requests) {
				String system = request.path("messages").get(0).path("content").asText();
				assertTrue(system.startsWith(prompt));
			}
		}
	}

	@Test
	void appleTabletAliasNormalizesOnlyExplicitTabletIntentAndKeepsBudget() throws Exception {
		String prompt = AiProductSearchService.buildPrompt(CATEGORIES);
		assertTrue(prompt.contains("“苹果平板”可写“iPad”"), prompt);
		assertTrue(prompt.contains("“苹果”“苹果汁”等水果语境不能改成数码品牌"), prompt);
		assertTrue(prompt.contains("“想买苹果平板” → {\"keyword\":\"iPad\",\"categoryId\":1}"), prompt);

		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"苹果平板\",\"maxPrice\":3000}",
				"{\"keyword\":\"苹果\"}",
				"{\"keyword\":\"苹果汁\"}",
				"{\"keyword\":\"iPhone\",\"categoryId\":1}",
				"{\"keyword\":\"iPad Air\",\"categoryId\":1}",
				"{\"keyword\":\"菠萝\",\"categoryId\":9}",
				"{\"keyword\":\"菠萝\",\"categoryId\":9}",
				"{\"keyword\":\"番茄 薯片\",\"categoryId\":7}",
				"{\"keyword\":\"苹果平板保护壳\"}",
				"{\"maxPriceDelta\":-500}")) {
			var service = service(peer.client(), CATEGORIES);
			var tablet = service.interpret("预算3000以内的苹果平板", null);
			assertEquals(new AiProductSearchService.Filters("iPad", 1L, null, new BigDecimal("3000"),
					false, null, null), tablet.filters());
			assertEquals("数码电子", tablet.categoryName());

			assertEquals("苹果", service.interpret("苹果", null).filters().keyword());
			assertEquals("苹果汁", service.interpret("苹果汁", null).filters().keyword());
			assertEquals(new AiProductSearchService.Filters("iPhone", 1L, null, null, false, null, null),
					service.interpret("苹果手机", null).filters());
			assertEquals(new AiProductSearchService.Filters("iPad Air", 1L, null, null, false, null, null),
					service.interpret("iPad Air", null).filters());
			assertEquals(new AiProductSearchService.Filters("菠萝", 9L, null, null, false, null, null),
					service.interpret("菠萝", null).filters());
			assertEquals(new AiProductSearchService.Filters("菠萝", 9L, null, null, false, null, null),
					service.interpret("凤梨", null).filters());
			assertEquals(new AiProductSearchService.Filters("番茄 薯片", 7L, null, null, false, null, null),
					service.interpret("番茄味薯片", null).filters());
			assertEquals(new AiProductSearchService.Filters("苹果平板保护壳", null, null, null, false, null, null),
					service.interpret("苹果平板保护壳", null).filters());

			var lowered = service.interpret("预算再降 500", tablet.filters());
			assertEquals(new AiProductSearchService.Filters("iPad", 1L, null, new BigDecimal("2500"),
					false, null, null), lowered.filters());
			assertEquals(10, peer.requests.size());
		}
	}

	@Test
	void appleTabletAliasPreservesModelsAndSkipsComparisonExclusionAndAccessories() throws Exception {
		var expectedBudget = new BigDecimal("5000");
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"苹果平板\",\"maxPrice\":5000}",
				"{\"keyword\":\"苹果平板Pro 256G\"}",
				"{\"keyword\":\"苹果\"}",
				"{\"keyword\":\"iPad mini\"}",
				"{\"keyword\":\"苹果平板\"}",
				"{\"keyword\":\"华为手机\"}",
				"{\"keyword\":\"保护套\"}",
				"{\"keyword\":\"钢化膜\"}",
				"{\"keyword\":\"苹果平板电脑\"}")) {
			var service = service(peer.client(), CATEGORIES);

			assertEquals(new AiProductSearchService.Filters("iPad Air", 1L, null, expectedBudget,
					false, null, null), service.interpret("预算5000以内的苹果平板 Air", null).filters());
			assertEquals(new AiProductSearchService.Filters("iPad Pro 256G", 1L, null, null,
					false, null, null), service.interpret("苹果平板Pro 256G", null).filters());
			assertEquals(new AiProductSearchService.Filters("iPad Air", 1L, null, null,
					false, null, null), service.interpret("苹果平板 Air", null).filters());
			assertEquals(new AiProductSearchService.Filters("iPad mini", 1L, null, null,
					false, null, null), service.interpret("苹果平板 Air 的替代款 mini", null).filters());
			assertEquals(new AiProductSearchService.Filters("苹果平板", null, null, null,
					false, null, null), service.interpret("苹果平板和华为平板哪个好", null).filters());
			assertEquals(new AiProductSearchService.Filters("华为手机", null, null, null,
					false, null, null), service.interpret("不要苹果平板，换华为手机", null).filters());
			assertEquals(new AiProductSearchService.Filters("保护套", null, null, null,
					false, null, null), service.interpret("苹果平板的保护套", null).filters());
			assertEquals(new AiProductSearchService.Filters("钢化膜", null, null, null,
					false, null, null), service.interpret("苹果平板用的钢化膜", null).filters());
			assertEquals(new AiProductSearchService.Filters("iPad", 1L, null, null,
					false, null, null), service.interpret("苹果平板电脑", null).filters());
			assertEquals(9, peer.requests.size());
		}
	}

	@Test
	void appleTabletAliasKeepsKeywordWhenDigitalCategoryIsAbsentWithoutGuessingId() throws Exception {
		var categories = Map.of(9L, "新鲜水果");
		String prompt = AiProductSearchService.buildPrompt(categories);
		assertTrue(prompt.contains("“想买苹果平板” → {\"keyword\":\"iPad\"}"));
		assertFalse(prompt.contains("“想买苹果平板” → {\"keyword\":\"iPad\",\"categoryId\""));
		assertFalse(prompt.contains("\"categoryId\":1"));
		assertFalse(prompt.contains("\"keyword\":\"iPad\",\"categoryId\""));
		assertFalse(prompt.contains("\"keyword\":\"iPhone\",\"categoryId\""));
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"苹果平板\"}")) {
			var service = service(peer.client(), categories);
			var result = service.interpret("苹果平板", null);
			assertEquals("iPad", result.filters().keyword());
			assertNull(result.filters().categoryId());
			assertNull(result.categoryName());
		}
	}

	@Test
	void synonymAndFollowUpExamplesAppearOnlyWhenTheirCategoriesExist() throws Exception {
		String prompt = AiProductSearchService.buildPrompt(CATEGORIES);
		assertTrue(prompt.contains("“凤梨”可写“菠萝”"));
		assertTrue(prompt.contains("“想吃凤梨” → {\"keyword\":\"菠萝\",\"categoryId\":9}"));
		assertTrue(prompt.contains("“换成酸奶”（已有条件 {\"categoryId\":9}） → {\"keyword\":\"酸奶\",\"categoryId\":null}"));
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"菠萝\"}")) {
			var service = service(peer.client(), CATEGORIES);
			var result = service.interpret("想吃凤梨", null);
			assertEquals("菠萝", result.filters().keyword());
			assertEquals(List.of(118L), search(loadFruitSnapshot(), result.filters()));
			assertTrue(peer.requests.getFirst().path("messages").get(0).path("content").asText()
					.startsWith(prompt));
		}
	}

	@Test
	void multiTurnChainUsesActualMergedPreviousAndKeepsStillApplicableRestrictions() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"电饭煲\",\"maxPrice\":300,\"sortBy\":\"price\",\"sortOrder\":\"asc\"}",
				"{\"keyword\":\"拉面\",\"categoryId\":null}",
				"{\"maxPriceDelta\":-50}",
				"{\"maxPrice\":null}")) {
			var service = service(peer.client(), CATEGORIES);
			var first = service.interpret("300元以内的电饭煲，价格从低到高", null);
			assertEquals(new AiProductSearchService.Filters("电饭煲", null, null, new BigDecimal("300"),
					false, "price", "asc"), first.filters());
			var replaced = service.interpret("换成拉面", first.filters());
			assertEquals(new AiProductSearchService.Filters("拉面", null, null, new BigDecimal("300"),
					false, "price", "asc"), replaced.filters());
			assertEquals(parsePrevious(userInput(peer.requests.get(1))).path("keyword").asText(), "电饭煲");
			assertEquals(0, parsePrevious(userInput(peer.requests.get(1))).path("maxPrice").decimalValue()
					.compareTo(new BigDecimal("300")));
			var lowered = service.interpret("预算再降 50", replaced.filters());
			assertEquals(new BigDecimal("250"), lowered.filters().maxPrice());
			assertEquals("拉面", lowered.filters().keyword());
			var cleared = service.interpret("取消预算", lowered.filters());
			assertNull(cleared.filters().maxPrice());
			assertEquals("拉面", cleared.filters().keyword());
			assertEquals("price", cleared.filters().sortBy());
			assertEquals(4, peer.requests.size());
		}
	}

	@Test
	void changingItemExplicitlyClearsIncompatibleCategory() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"categoryId\":9}",
				"{\"keyword\":\"酸奶\",\"categoryId\":null}")) {
			var service = service(peer.client(), CATEGORIES);
			var fruit = service.interpret("想买点水果吃", null);
			assertEquals(new AiProductSearchService.Filters(null, 9L, null, null, false, null, null),
					fruit.filters());
			var yogurt = service.interpret("换成酸奶", fruit.filters());
			assertEquals(new AiProductSearchService.Filters("酸奶", null, null, null, false, null, null),
					yogurt.filters());
			JsonNode previous = parsePrevious(userInput(peer.requests.get(1)));
			assertTrue(previous.path("categoryId").isIntegralNumber());
			assertEquals(9L, previous.path("categoryId").asLong());
			assertTrue(previous.path("keyword").isNull());
			String system = peer.requests.get(1).path("messages").get(0).path("content").asText();
			assertTrue(system.contains("“换成酸奶”（已有条件 {\"categoryId\":9}） → {\"keyword\":\"酸奶\",\"categoryId\":null}"));
		}
	}

	@Test
	void cancelBudgetAndStartNewSearchUseDistinctPreviousStates() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"耳机\",\"maxPrice\":300,\"inStock\":true,\"sortBy\":\"price\",\"sortOrder\":\"asc\"}",
				"{\"maxPrice\":null}",
				"{\"categoryId\":7}")) {
			var service = service(peer.client(), CATEGORIES);
			var first = service.interpret("300元以内有货的耳机，价格从低到高", null);
			var cancelled = service.interpret("取消预算", first.filters());
			assertNull(cancelled.filters().maxPrice());
			assertEquals("耳机", cancelled.filters().keyword());
			assertTrue(cancelled.filters().inStock());
			assertEquals("price", cancelled.filters().sortBy());
			JsonNode cancelPrevious = parsePrevious(userInput(peer.requests.get(1)));
			assertEquals(300, cancelPrevious.path("maxPrice").asInt());
			assertTrue(cancelPrevious.path("inStock").asBoolean());

			var newSearch = service.interpret("我想买点零食", null);
			assertEquals(new AiProductSearchService.Filters(null, 7L, null, null, false, null, null),
					newSearch.filters());
			JsonNode newSearchPrevious = parsePrevious(userInput(peer.requests.get(2)));
			assertTrue(newSearchPrevious.path("keyword").isNull());
			assertTrue(newSearchPrevious.path("categoryId").isNull());
			assertTrue(newSearchPrevious.path("maxPrice").isNull());
			assertFalse(newSearchPrevious.path("inStock").asBoolean());
			assertTrue(newSearchPrevious.path("sortBy").isNull());
			assertTrue(userInput(peer.requests.get(2)).endsWith("\n用户本轮需求：我想买点零食"));
		}
	}

	@Test
	void singleTurnFixedPreviousChecksAreSeparateFromEndToEndChains() throws Exception {
		var fixedPrevious = new AiProductSearchService.Filters("水果", 9L, null, new BigDecimal("100"),
				false, "sales", "desc");
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"酸奶\",\"categoryId\":null,\"maxPrice\":null}")) {
			var service = service(peer.client(), CATEGORIES);
			var plan = service.interpret("换成酸奶，不要预算上限了", fixedPrevious);
			assertEquals(new AiProductSearchService.Filters("酸奶", null, null, null, false, "sales", "desc"),
					plan.filters());
			assertEquals(1, peer.requests.size());
			JsonNode previous = parsePrevious(userInput(peer.requests.getFirst()));
			assertEquals("水果", previous.path("keyword").asText());
			assertEquals(9L, previous.path("categoryId").asLong());
			assertEquals(100, previous.path("maxPrice").asInt());
			assertEquals("sales", previous.path("sortBy").asText());
			assertEquals("desc", previous.path("sortOrder").asText());
			assertTrue(peer.requests.getFirst().path("messages").get(0).path("content").asText()
					.startsWith(AiProductSearchService.buildPrompt(CATEGORIES)));
		}
	}

	@Test
	void syntheticOutOfStockSampleVerifiesInStockMergeAndFiltering() throws Exception {
		var synthetic = List.of(
				new Product(1L, "有货蓝牙耳机", 12L, new BigDecimal("100"), new BigDecimal("100"), 5, 1),
				new Product(2L, "缺货蓝牙耳机", 12L, new BigDecimal("80"), new BigDecimal("80"), 0, 1),
				new Product(3L, "有货头戴式耳机", 12L, new BigDecimal("90"), new BigDecimal("90"), 3, 1));
		assertTrue(loadFruitSnapshot().stream().allMatch(product -> product.stock() > 0));
		var empty = new AiProductSearchService.Filters(null, null, null, null, false, null, null);
		var withStock = AiProductSearchService.merge(JSON.readTree("{\"keyword\":\"蓝牙耳机\",\"inStock\":true}"),
				empty, Set.of(12L));
		assertTrue(withStock.inStock());
		assertEquals(List.of(1L), search(synthetic, withStock));
		var withoutStock = AiProductSearchService.merge(JSON.readTree("{\"keyword\":\"蓝牙耳机\"}"), empty, Set.of(12L));
		assertFalse(withoutStock.inStock());
		assertEquals(List.of(1L, 2L), search(synthetic, withoutStock));
		var cleared = AiProductSearchService.merge(JSON.readTree("{\"inStock\":null}"), withStock, Set.of(12L));
		assertFalse(cleared.inStock());
		assertEquals("蓝牙耳机", cleared.keyword());
		var inherited = AiProductSearchService.merge(JSON.readTree("{\"maxPrice\":120}"), withStock, Set.of(12L));
		assertTrue(inherited.inStock());
	}

	@Test
	void dynamicCategoryIdsAndMissingCategoriesChangeRequestAssemblyAndValidation() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"苹果\",\"categoryId\":777}")) {
			var service = service(peer.client(), Map.of(777L, "新鲜水果"));
			var result = service.interpret("想买点苹果吃", null);
			assertEquals(777L, result.filters().categoryId());
			assertEquals("新鲜水果", result.categoryName());
			String system = peer.requests.getFirst().path("messages").get(0).path("content").asText();
			assertTrue(system.contains("\"keyword\":\"菠萝\",\"categoryId\":777"));
			String user = userInput(peer.requests.getFirst());
			assertTrue(user.contains("\"777\":\"新鲜水果\""));
			assertFalse(system.contains("\"keyword\":\"iPhone\",\"categoryId\""));
			assertTrue(system.contains("“想买个苹果手机” → {\"keyword\":\"iPhone\"}"));
		}
		try (var peer = new StructuredOutputPeer("{\"categoryId\":777}", "{\"keyword\":\"菠萝\"}")) {
			var service = service(peer.client(), Map.of(3L, "手机"));
			String message = assertThrows(BusinessException.class,
					() -> service.interpret("想吃水果", null)).getMessage();
			assertEquals("AI 返回的搜索条件无效，请换一种说法", message);
			String system = peer.requests.getFirst().path("messages").get(0).path("content").asText();
			assertFalse(system.contains("新鲜水果"));
			assertFalse(Pattern.compile("\"categoryId\":\\d").matcher(system).find());
			var fallback = service.interpret("我想吃菠萝", null);
			assertEquals("菠萝", fallback.filters().keyword());
			assertNull(fallback.filters().categoryId());
			assertEquals(2, peer.requests.size());
		}
	}

	@Test
	void malformedOutputStillUsesExistingFormatCorrectionWithoutChangingModelOptions() throws Exception {
		try (var peer = new StructuredOutputPeer("这不是 JSON", "{\"keyword\":\"菠萝\"}")) {
			var service = service(peer.client(), CATEGORIES);
			var plan = service.interpret("我想吃菠萝", null);
			assertEquals("菠萝", plan.filters().keyword());
			assertEquals(2, peer.requests.size());
			for (JsonNode request : peer.requests) {
				assertEquals("deepseek-chat", request.path("model").asText());
				assertFalse(request.has("temperature"));
				assertFalse(request.has("top_p"));
				assertTrue(request.path("messages").get(0).path("content").asText().contains("\"$schema\""));
			}
		}
	}

	private static void assertAllCategoryIdsComeFromRuntimeMapping(String prompt, Set<Long> allowed) {
		var found = categoryIdsIn(prompt);
		assertTrue(found.size() >= 3);
		assertTrue(allowed.containsAll(found), "unexpected category ids " + found);
	}

	private static Set<Long> categoryIdsIn(String prompt) {
		var found = new java.util.HashSet<Long>();
		var matcher = Pattern.compile("\"categoryId\":(\\d+)").matcher(prompt);
		while (matcher.find()) found.add(Long.parseLong(matcher.group(1)));
		return found;
	}

	private AiProductSearchService service(ChatClient client, Map<Long, String> categories) {
		var list = categories.entrySet().stream().map(entry -> {
			var category = new Category();
			category.setId(entry.getKey());
			category.setName(entry.getValue());
			return category;
		}).toList();
		var categoryService = (CategoryService) Proxy.newProxyInstance(CategoryService.class.getClassLoader(),
				new Class<?>[]{CategoryService.class}, (proxy, method, args) -> {
					assertEquals("selectList", method.getName());
					assertEquals(UserRoleConstants.ROLE_USER, args[0]);
					return list;
				});
		return new AiProductSearchService(client, mapper, categoryService, null);
	}

	private static Map<Long, String> categories(Object... pairs) {
		var result = new LinkedHashMap<Long, String>();
		for (int i = 0; i < pairs.length; i += 2) result.put((Long) pairs[i], (String) pairs[i + 1]);
		return result;
	}

	private static String userInput(JsonNode request) {
		return request.path("messages").get(1).path("content").asText();
	}

	private JsonNode parsePrevious(String userInput) throws IOException {
		String prefix = "\n已有条件：";
		int start = userInput.indexOf(prefix) + prefix.length();
		int end = userInput.indexOf("\n用户本轮需求：");
		return mapper.readTree(userInput.substring(start, end));
	}

	private static List<Product> loadFruitSnapshot() throws IOException {
		try (var stream = AiProductSearchPromptOfflineTest.class
				.getResourceAsStream("/ai-search/fresh-fruit-snapshot.csv")) {
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines()
					.skip(1).filter(line -> !line.isBlank()).map(line -> {
						String[] parts = line.split(",", -1);
						return new Product(Long.parseLong(parts[0]), parts[1], Long.parseLong(parts[2]),
								new BigDecimal(parts[3]), new BigDecimal(parts[4]),
								Integer.parseInt(parts[5]), Integer.parseInt(parts[6]));
					}).toList();
		}
	}

	/** 测试替身：按 ProductMapper.xml 的公开筛选语义在隔离样本上求候选集，不连接数据库。 */
	private static List<Long> search(List<Product> products, AiProductSearchService.Filters filters) {
		String keyword = filters.keyword() == null ? null
				: filters.keyword().trim().toLowerCase(Locale.ROOT);
		return products.stream()
				.filter(product -> product.status() == 1)
				.filter(product -> filters.categoryId() == null || product.categoryId() == filters.categoryId())
				.filter(product -> keyword == null || product.name().toLowerCase(Locale.ROOT).contains(keyword))
				.filter(product -> filters.minPrice() == null
						|| product.effectivePrice().compareTo(filters.minPrice()) >= 0)
				.filter(product -> filters.maxPrice() == null
						|| product.effectivePrice().compareTo(filters.maxPrice()) <= 0)
				.filter(product -> !filters.inStock() || product.stock() > 0)
				.map(Product::id)
				.sorted()
				.toList();
	}

	private record Product(long id, String name, long categoryId, BigDecimal price,
	                       BigDecimal effectivePrice, int stock, int status) {}
}
