package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.service.ai.ProductSearchAliasConfig.Entry;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductSearchAliasConfigTest {
	@Test
	void bundledConfigProvidesExpectedAliasesFromResource() {
		var config = ProductSearchAliasConfig.defaultConfig();
		Map<String, Entry> byCanonical = config.entries().stream()
				.collect(Collectors.toMap(Entry::canonical, entry -> entry));
		assertEquals(List.of("苹果平板电脑", "苹果平板"), byCanonical.get("iPad").aliases());
		assertEquals("数码电子", byCanonical.get("iPad").categoryName());
		assertEquals("想买苹果平板", byCanonical.get("iPad").example());
		assertEquals(List.of("苹果手机"), byCanonical.get("iPhone").aliases());
		assertEquals(List.of("凤梨"), byCanonical.get("菠萝").aliases());
		assertEquals("新鲜水果", byCanonical.get("菠萝").categoryName());
		assertEquals(3, config.entries().size());

		Map<Long, String> categories = Map.of(9L, "新鲜水果", 1L, "数码电子");
		assertEquals(1L, config.categoryIdOf(byCanonical.get("iPad"), categories));
		assertEquals(9L, config.categoryIdOf(byCanonical.get("菠萝"), categories));
		assertNull(config.categoryIdOf(byCanonical.get("iPad"), Map.of(9L, "新鲜水果")));
	}

	@Test
	void missingOrMalformedConfigFallsBackToEmpty() {
		assertTrue(ProductSearchAliasConfig.load(null).entries().isEmpty());
		assertTrue(ProductSearchAliasConfig.parse(null).entries().isEmpty());
		assertTrue(ProductSearchAliasConfig.parse("  ").entries().isEmpty());
		assertTrue(ProductSearchAliasConfig.parse("{ not json").entries().isEmpty());
		assertTrue(ProductSearchAliasConfig.parse("[]").entries().isEmpty());
		assertTrue(ProductSearchAliasConfig.parse("{\"entries\":null}").entries().isEmpty());
		assertTrue(ProductSearchAliasConfig.parse("{\"entries\":[null,{}]}").entries().isEmpty());
		var stream = new ByteArrayInputStream("{\"entries\":[{\"canonical\":\"iPad\",\"aliases\":[\"苹果平板\"]}]}"
				.getBytes(StandardCharsets.UTF_8));
		var loaded = ProductSearchAliasConfig.load(stream);
		assertEquals(List.of("苹果平板"), loaded.entries().getFirst().aliases());
		assertEquals("iPad", loaded.entries().getFirst().canonical());
	}

	@Test
	void duplicateCanonicalMergesAliasesAndKeepsFirstMetadata() {
		var config = ProductSearchAliasConfig.parse("""
				{"entries":[
				  {"canonical":"iPad","aliases":["苹果平板"],"categoryName":"数码电子","example":"想买苹果平板"},
				  {"canonical":"iPad","aliases":["苹果平板","ipad平板"],"categoryName":"忽略分类","example":"忽略示例"},
				  {"canonical":"iphone","aliases":["苹果手机"]}
				]}
				""");
		assertEquals(2, config.entries().size());
		var ipad = config.entries().getFirst();
		assertEquals("iPad", ipad.canonical());
		assertEquals(List.of("苹果平板", "ipad平板"), ipad.aliases());
		assertEquals("数码电子", ipad.categoryName());
		assertEquals("想买苹果平板", ipad.example());
		var iphone = config.entries().get(1);
		assertEquals("iphone", iphone.canonical());
		assertEquals(List.of("苹果手机"), iphone.aliases());
	}

	@Test
	void ambiguousOrInvalidAliasesAreRejected() {
		var config = ProductSearchAliasConfig.parse("""
				{"entries":[
				  {"canonical":"iPad","aliases":["平板电脑","iPad","菠萝","单","带\\\"引号","带\\\\斜杠","太长太长太长太长太长太长","苹果平板"]},
				  {"canonical":"平板","aliases":["平板电脑","苹果平板"]},
				  {"canonical":"菠萝","aliases":["凤梨"],"badField":1}
				]}
				""");
		Map<String, List<String>> aliases = config.entries().stream()
				.collect(Collectors.toMap(Entry::canonical, Entry::aliases));
		// “平板电脑”同时指向 iPad 与 平板，“苹果平板”同时指向 iPad 与 平板，均禁用；
		// 与规范词同名的“iPad”“菠萝”被禁用；单字、引号、反斜杠、超长别名被丢弃。
		assertNull(aliases.get("iPad"));
		assertNull(aliases.get("平板"));
		assertEquals(List.of("凤梨"), aliases.get("菠萝"));
		assertEquals(1, config.entries().size());
	}

	@Test
	void aliasesEqualToAnyCanonicalAreDisabledAndLimitsAreEnforced() {
		var config = ProductSearchAliasConfig.parse("""
				{"entries":[
				  {"canonical":"手机","aliases":["安卓手机"]},
				  {"canonical":"iPhone","aliases":["手机","苹果手机","安卓手机"]}
				]}
				""");
		// “手机”与已有规范词同名被禁用；“安卓手机”指向两个规范词也有歧义被禁用，
		// 导致“手机”词条没有可用别名而被丢弃，只剩 iPhone 的“苹果手机”。
		assertEquals(1, config.entries().size());
		assertEquals("iPhone", config.entries().getFirst().canonical());
		assertEquals(List.of("苹果手机"), config.entries().getFirst().aliases());

		var unlimited = ProductSearchAliasConfig.parse("""
				{"entries":[
				  {"canonical":"耳机","aliases":["a1","a2","a3","a4","a5","a6","a7","a8"]}
				]}
				""");
		assertEquals(6, unlimited.entries().getFirst().aliases().size());
		assertEquals(List.of("a1", "a2", "a3", "a4", "a5", "a6"), unlimited.entries().getFirst().aliases());

		var many = new StringBuilder("{\"entries\":[");
		for (int i = 0; i < 25; i++) {
			if (i > 0) many.append(',');
			many.append("{\"canonical\":\"商品").append(i).append("\",\"aliases\":[\"别名").append(i).append("\"]}");
		}
		many.append("]}");
		assertEquals(20, ProductSearchAliasConfig.parse(many.toString()).entries().size());
	}

	@Test
	void categoryResolutionDoesNotGuessWhenCategoryMatchesIsMissingOrDuplicated() {
		var config = ProductSearchAliasConfig.parse("""
				{"entries":[
				  {"canonical":"iPad","aliases":["苹果平板"],"categoryName":"数码电子","example":"想买苹果平板"},
				  {"canonical":"菠萝","aliases":["凤梨"],"categoryName":"新鲜水果"}
				]}
				""");
		Entry ipad = config.entries().getFirst();
		Entry pineapple = config.entries().getLast();

		Map<Long, String> categories = new LinkedHashMap<>();
		categories.put(1L, "数码电子");
		categories.put(2L, "数码电子");
		categories.put(9L, "新鲜水果");
		assertNull(config.categoryIdOf(ipad, categories));
		assertEquals(9L, config.categoryIdOf(pineapple, categories));
		assertNull(config.categoryIdOf(ipad, null));
		assertNull(config.categoryIdOf(null, categories));
	}

	@Test
	void configDrivenAliasesAndPromptWorkWithoutCodeChanges() throws Exception {
		var config = ProductSearchAliasConfig.parse("""
				{"entries":[
				  {"canonical":"笔记本电脑","aliases":["手提电脑","本本"],"categoryName":"数码电子","example":"想买手提电脑"}
				]}
				""");
		Map<Long, String> categories = Map.of(1L, "数码电子", 9L, "新鲜水果");
		String prompt = AiProductSearchService.buildPrompt(categories, config);
		assertTrue(prompt.contains("“本本”可写“笔记本电脑”"));
		assertTrue(prompt.contains("“想买手提电脑” → {\"keyword\":\"笔记本电脑\",\"categoryId\":1}"));

		var filters = new AiProductSearchService.Filters("本本", null, null, null, false, null, null);
		var normalized = ProductSearchAliasResolver.normalize("想买个本本", filters, categories, config);
		assertEquals("笔记本电脑", normalized.keyword());
		assertEquals(1L, normalized.categoryId());

		var stockFilters = new AiProductSearchService.Filters("本本", null, null, null, true, null, null);
		var untouched = ProductSearchAliasResolver.normalize("只看有货", stockFilters, categories, config);
		assertEquals(stockFilters, untouched);

		var empty = ProductSearchAliasResolver.normalize("苹果平板",
				new AiProductSearchService.Filters("苹果平板", null, null, null, false, null, null),
				categories, ProductSearchAliasConfig.empty());
		assertEquals("苹果平板", empty.keyword());
		assertNull(empty.categoryId());
	}

	@Test
	void duplicateRuntimeCategoriesDoNotProduceNumericIdsInPromptOrFilters() throws Exception {
		Map<Long, String> duplicated = Map.of(1L, "数码电子", 2L, "数码电子");
		String prompt = AiProductSearchService.buildPrompt(duplicated);
		assertTrue(prompt.contains("“想买苹果平板” → {\"keyword\":\"iPad\"}"));
		assertTrue(prompt.contains("“想买个苹果手机” → {\"keyword\":\"iPhone\"}"));
		assertEquals("“想买苹果平板” → {\"keyword\":\"iPad\"}", prompt.lines()
				.filter(line -> line.contains("想买苹果平板")).findFirst().orElseThrow().substring(2));
		var ipad = ProductSearchAliasConfig.defaultConfig().entries().stream()
				.filter(entry -> "iPad".equals(entry.canonical())).findFirst().orElseThrow();
		assertNull(ProductSearchAliasConfig.defaultConfig().categoryIdOf(ipad, duplicated));

		var filters = new AiProductSearchService.Filters("苹果平板", null, null, null, false, null, null);
		var normalized = ProductSearchAliasResolver.normalize("苹果平板", filters, duplicated,
				ProductSearchAliasConfig.defaultConfig());
		assertEquals("iPad", normalized.keyword());
		assertNull(normalized.categoryId());
	}

	@Test
	void sampleCategoryEntityHelperMatchesMapperShape() {
		var category = new Category();
		category.setId(9L);
		category.setName("新鲜水果");
		assertEquals(9L, category.getId());
		assertEquals("新鲜水果", category.getName());
		assertEquals(new ObjectMapper().valueToTree(category).path("id").asLong(), 9L);
	}
}