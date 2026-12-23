package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.service.ai.AiProductSearchService.Filters;
import com.nex.nexmart.service.ai.AiProductSearchService.SearchPlan;
import com.nex.nexmart.service.ai.AiProductSearchService.UnsupportedCondition;
import com.nex.nexmart.service.ai.AiProductSearchService.UnsupportedHint;
import com.nex.nexmart.service.intf.CategoryService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiSearchUnsupportedTest {
	private final ObjectMapper mapper = new ObjectMapper();
	private static final Map<Long, String> CATEGORIES = categories(
			9L, "新鲜水果", 1L, "数码电子", 7L, "食品零食");

	@Test
	void exclusionNotAppliedIsReportedAndNeverBecomesPositiveKeyword() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"小米 手机\",\"maxPrice\":3000}")) {
			var plan = service(peer.client(), CATEGORIES).interpret("3000 元以内的手机，不要小米", null);
			assertEquals("手机", plan.filters().keyword());
			assertEquals(new BigDecimal("3000"), plan.filters().maxPrice());
			assertUnsupported(plan, "brand_exclusion", "小米",
					"暂未应用：排除品牌「小米」。结果中仍可能包含该品牌。");
			assertFalse(plan.filters().keyword().contains("小米"));
			assertFalse(mapper.writeValueAsString(plan.filters()).contains("unsupported"));
			assertFalse(mapper.writeValueAsString(plan.filters()).contains("暂未应用"));
		}
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"手机\",\"maxPrice\":3000}")) {
			// 模型漏报限制时，由确定性规则补上提示。
			var plan = service(peer.client(), CATEGORIES).interpret("3000元以内的手机，不要小米", null);
			assertEquals("手机", plan.filters().keyword());
			assertUnsupported(plan, "brand_exclusion", "小米");
		}
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"小米 手机\",\"maxPrice\":3000,\"unsupported\":[{\"type\":\"brand_exclusion\",\"term\":\"小米\"}]}")) {
			// 模型自己报告了排除条件但仍把被排除词写进关键词：仍要清理关键词且不重复提示。
			var plan = service(peer.client(), CATEGORIES).interpret("3000元以内的手机，不要小米", null);
			assertEquals("手机", plan.filters().keyword());
			assertEquals(1, plan.unsupported().size());
			assertUnsupported(plan, "brand_exclusion", "小米");
		}
	}

	@Test
	void productChoiceIsNotTurnedIntoRequiredKeywords() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"手机 平板\"}")) {
			var error = assertThrows(BusinessException.class,
					() -> service(peer.client(), CATEGORIES).interpret("手机或者平板", null));
			assertEquals("当前只识别到暂未生效的要求，请补充要搜索的商品名称或选择一个商品类别", error.getMessage());
		}
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"手机 平板\",\"maxPrice\":3000}")) {
			var plan = service(peer.client(), CATEGORIES).interpret("3000 元以内的手机或者平板", null);
			assertNull(plan.filters().keyword());
			assertEquals(new BigDecimal("3000"), plan.filters().maxPrice());
			assertEquals(1, plan.unsupported().size());
			assertEquals("product_choice", plan.unsupported().getFirst().code());
			assertEquals("手机或者平板", plan.unsupported().getFirst().term());
			assertTrue(plan.unsupported().getFirst().message().contains("任选其一"));
		}
		try (var peer = new StructuredOutputPeer(
				"{\"categoryId\":1,\"unsupported\":[{\"type\":\"product_choice\",\"term\":\"手机或者平板\"}]}")) {
			var plan = service(peer.client(), CATEGORIES).interpret("手机或者平板", null);
			assertEquals(1L, plan.filters().categoryId());
			assertNull(plan.filters().keyword());
			assertUnsupported(plan, "product_choice", "手机或者平板");
		}
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"番茄 薯片\",\"categoryId\":7}")) {
			// 同一商品的多个关键词不是任选其一。
			var plan = service(peer.client(), CATEGORIES).interpret("番茄味薯片", null);
			assertEquals("番茄 薯片", plan.filters().keyword());
			assertTrue(plan.unsupported().isEmpty());
		}
	}

	@Test
	void colorRequirementIsReportedWithoutClaimingSkuFiltering() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"黑色 耳机\"}")) {
			var plan = service(peer.client(), CATEGORIES).interpret("黑色耳机", null);
			assertEquals("耳机", plan.filters().keyword());
			assertUnsupported(plan, "color", "黑色",
					"暂未应用：颜色要求「黑色」。结果未按颜色筛选，无法确认该颜色有货。");
		}
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"耳机\"}")) {
			var plan = service(peer.client(), CATEGORIES).interpret("黑色耳机", null);
			assertEquals("耳机", plan.filters().keyword());
			assertUnsupported(plan, "color", "黑色");
		}
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"四件套\",\"unsupported\":[{\"type\":\"spec\",\"term\":\"纯棉\"}]}")) {
			var plan = service(peer.client(), CATEGORIES).interpret("想要纯棉的四件套", null);
			assertEquals("四件套", plan.filters().keyword());
			assertUnsupported(plan, "spec", "纯棉", "暂未应用：规格要求「纯棉」。无法确认对应规格或库存。");
		}
	}

	@Test
	void ordinaryProductsAreNotMisreportedAsUnsupported() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"苹果\"}",
				"{\"keyword\":\"苹果汁\"}",
				"{\"keyword\":\"菠萝\",\"categoryId\":9}",
				"{\"keyword\":\"菠萝\",\"categoryId\":9}",
				"{\"categoryId\":9}",
				"{\"keyword\":\"番茄 薯片\",\"categoryId\":7}",
				"{\"keyword\":\"小米手环\"}")) {
			var service = service(peer.client(), CATEGORIES);
			List<SearchPlan> plans = List.of(
					service.interpret("苹果", null),
					service.interpret("苹果汁", null),
					service.interpret("凤梨", null),
					service.interpret("菠萝", null),
					service.interpret("水果", null),
					service.interpret("番茄味薯片", null),
					service.interpret("小米手环", null));
			for (SearchPlan plan : plans) assertTrue(plan.unsupported().isEmpty(), "unexpected notice: " + plan);
			assertEquals("苹果", plans.get(0).filters().keyword());
			assertEquals("苹果汁", plans.get(1).filters().keyword());
			assertEquals(new Filters("菠萝", 9L, null, null, false, null, null), plans.get(2).filters());
			assertEquals(new Filters("菠萝", 9L, null, null, false, null, null), plans.get(3).filters());
			assertEquals(new Filters(null, 9L, null, null, false, null, null), plans.get(4).filters());
			assertEquals("番茄 薯片", plans.get(5).filters().keyword());
			assertEquals("小米手环", plans.get(6).filters().keyword());
			assertEquals(7, peer.requests.size());
		}
	}

	@Test
	void modelReportedUnsupportedIsSanitizedAndBounded() throws Exception {
		String reply = """
				{"keyword":"耳机","unsupported":[
				{"type":"unknown_type","term":"耳机"},
				{"type":"color","term":"<img src=x onerror=alert(1)>"},
				{"type":"brand_exclusion","term":"这是一个非常非常非常非常非常非常长的名称"},
				{"type":"spec","term":"不存在的词"},
				{"type":"spec","term":"纯棉"},
				{"type":"spec","term":"纯棉"},
				{"type":"spec","term":"加厚"},
				{"type":"spec","term":"透气"},
				{"type":"spec","term":"轻便"},
				{"type":"color","term":"黑色"},
				{"type":"brand_exclusion"}]}
				""";
		try (var peer = new StructuredOutputPeer(reply)) {
			var plan = service(peer.client(), CATEGORIES).interpret("想要纯棉加厚透气轻便的耳机", null);
			assertEquals("耳机", plan.filters().keyword());
			assertEquals(3, plan.unsupported().size());
			assertEquals(List.of("spec", "spec", "spec"),
					plan.unsupported().stream().map(UnsupportedCondition::code).toList());
			assertEquals(List.of("纯棉", "加厚", "透气"),
					plan.unsupported().stream().map(UnsupportedCondition::term).toList());
			for (UnsupportedCondition condition : plan.unsupported()) {
				assertTrue(condition.message().startsWith("暂未应用："));
				assertFalse(condition.message().contains("<"));
				assertFalse(condition.message().contains("不存在"));
				assertTrue(condition.message().length() < 80);
			}
			assertEquals(1, plan.unsupported().stream().filter(item -> "纯棉".equals(item.term())).count());
		}
	}

	@Test
	void unsupportedFollowsFollowUpsAndClearsOnRevocationOrTargetChange() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"手机\",\"maxPrice\":3000}",
				"{\"inStock\":true}",
				"{\"unsupported\":[]}",
				"{\"keyword\":\"华为手机\"}",
				"{\"keyword\":\"华为手机\"}")) {
			var service = service(peer.client(), CATEGORIES);
			SearchPlan first = service.interpret("3000 元以内的手机，不要小米", null);
			assertUnsupported(first, "brand_exclusion", "小米");

			SearchPlan second = service.interpret("只看有货", first.filters(), hints(first));
			assertEquals(new Filters("手机", null, null, new BigDecimal("3000"), true, null, null),
					second.filters());
			assertUnsupported(second, "brand_exclusion", "小米");
			String secondInput = userInput(peer.requests.get(1));
			assertTrue(secondInput.contains("此前未应用的要求：[{\"code\":\"brand_exclusion\",\"term\":\"小米\"}]"));
			assertTrue(secondInput.contains("\n已有条件："));

			SearchPlan third = service.interpret("品牌不限", second.filters(), hints(second));
			assertEquals(second.filters(), third.filters());
			assertTrue(third.filters().inStock());
			assertTrue(third.unsupported().isEmpty());

			SearchPlan switched = service.interpret("换成华为手机", third.filters(), List.of(
					new UnsupportedHint("color", "黑色")));
			assertEquals("华为手机", switched.filters().keyword());
			assertTrue(switched.unsupported().isEmpty());

			SearchPlan excludedButSwitched = service.interpret("不要苹果平板，换华为手机", null);
			assertEquals("华为手机", excludedButSwitched.filters().keyword());
			assertNull(excludedButSwitched.filters().categoryId());
			assertTrue(excludedButSwitched.unsupported().isEmpty());
		}
	}

	@Test
	void previousHintsWithInvalidValuesAreDropped() throws Exception {
		var previous = new Filters("耳机", null, null, null, false, null, null);
		try (var peer = new StructuredOutputPeer("{\"inStock\":true}")) {
			var plan = service(peer.client(), CATEGORIES).interpret("只看有货", previous, List.of(
					new UnsupportedHint("brand_exclusion", "这是一个超过长度限制的非常非常长的品牌名"),
					new UnsupportedHint("color", "<script>alert(1)</script>"),
					new UnsupportedHint("unknown", "耳机"),
					new UnsupportedHint("spec", "纯棉")));
			assertEquals(1, plan.unsupported().size());
			assertUnsupported(plan, "spec", "纯棉");
		}
	}

	@Test
	void onlyUnsupportedWithoutBaseConditionAsksForProductOrCategory() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"keyword\":\"小米\"}")) {
			var error = assertThrows(BusinessException.class,
					() -> service(peer.client(), CATEGORIES).interpret("不要小米", null));
			assertEquals("当前只识别到暂未生效的要求，请补充要搜索的商品名称或选择一个商品类别", error.getMessage());
		}
		try (var peer = new StructuredOutputPeer("{\"unsupported\":[]}")) {
			var error = assertThrows(BusinessException.class,
					() -> service(peer.client(), CATEGORIES).interpret("品牌不限", null));
			assertEquals("请补充要找的商品、预算或库存要求", error.getMessage());
		}
	}

	@Test
	void budgetErrorsDistinguishMissingBudgetBelowZeroConflictAndFormat() throws Exception {
		var base = new Filters("电饭煲", null, null, new BigDecimal("300"), false, null, null);
		var belowZero = assertThrows(BusinessException.class,
				() -> AiProductSearchService.merge(mapper.readTree("{\"maxPriceDelta\":-500}"), base, Set.of(9L, 1L, 7L)));
		assertEquals("调整后的预算低于 0 元，请设置新的预算或取消预算限制", belowZero.getMessage());

		var noBudget = assertThrows(BusinessException.class,
				() -> AiProductSearchService.merge(mapper.readTree("{\"maxPriceDelta\":-50}"),
						new Filters("电饭煲", null, null, null, false, null, null), Set.of(9L)));
		assertEquals("请先给出预算上限，再调整预算", noBudget.getMessage());

		var conflict = assertThrows(BusinessException.class,
				() -> AiProductSearchService.merge(mapper.readTree("{\"minPrice\":4000}"), base, Set.of(9L)));
		assertEquals("最低价不能高于最高价，请调整预算", conflict.getMessage());

		var negativeExplicit = assertThrows(BusinessException.class,
				() -> AiProductSearchService.merge(mapper.readTree("{\"maxPrice\":-1}"), base, Set.of(9L)));
		assertEquals("价格须为有效金额，最多两位小数", negativeExplicit.getMessage());

		var zero = AiProductSearchService.merge(mapper.readTree("{\"maxPrice\":0}"), base, Set.of(9L));
		assertEquals(BigDecimal.ZERO, zero.maxPrice());
		var zeroThenBelow = assertThrows(BusinessException.class,
				() -> AiProductSearchService.merge(mapper.readTree("{\"maxPriceDelta\":-1}"), zero, Set.of(9L)));
		assertEquals("调整后的预算低于 0 元，请设置新的预算或取消预算限制", zeroThenBelow.getMessage());
	}

	@Test
	void multiTurnBudgetChainKeepsPreviousResultOnFailedStep() throws Exception {
		try (var peer = new StructuredOutputPeer(
				"{\"keyword\":\"电饭煲\",\"maxPrice\":300}",
				"{\"maxPriceDelta\":-50}",
				"{\"maxPriceDelta\":-500}")) {
			var service = service(peer.client(), CATEGORIES);
			var first = service.interpret("300元以内的电饭煲", null);
			assertEquals(new BigDecimal("300"), first.filters().maxPrice());
			var second = service.interpret("再降 50", first.filters());
			assertEquals(new BigDecimal("250"), second.filters().maxPrice());
			var failed = assertThrows(BusinessException.class,
					() -> service.interpret("再降 500", second.filters()));
			assertEquals("调整后的预算低于 0 元，请设置新的预算或取消预算限制", failed.getMessage());
			assertEquals(new BigDecimal("250"), second.filters().maxPrice());
			assertEquals(3, peer.requests.size());
		}
	}

	private static void assertUnsupported(SearchPlan plan, String code, String term) {
		assertTrue(plan.unsupported().stream().anyMatch(item -> code.equals(item.code()) && term.equals(item.term())),
				"missing unsupported " + code + "/" + term + " in " + plan.unsupported());
	}

	private static void assertUnsupported(SearchPlan plan, String code, String term, String message) {
		assertUnsupported(plan, code, term);
		assertTrue(plan.unsupported().stream().anyMatch(item -> message.equals(item.message())),
				"unexpected message in " + plan.unsupported());
	}

	private static List<UnsupportedHint> hints(SearchPlan plan) {
		List<UnsupportedHint> hints = new ArrayList<>();
		for (UnsupportedCondition condition : plan.unsupported()) {
			hints.add(new UnsupportedHint(condition.code(), condition.term()));
		}
		return hints;
	}

	private static String userInput(JsonNode request) {
		return request.path("messages").get(1).path("content").asText();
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
}