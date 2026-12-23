package com.nex.nexmart.service.impl.product;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.controller.user.product.ProductController;
import com.nex.nexmart.config.MybatisPlusConfig;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.PromotionMapper;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.ai.AiProductSearchService;
import com.nex.nexmart.service.ai.AiContextService;
import com.nex.nexmart.service.ai.AiSearchRecommendationService;
import com.nex.nexmart.service.impl.PromotionServiceImpl;
import com.nex.nexmart.service.intf.CategoryService;
import com.nex.nexmart.service.intf.product.SearchService;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PromotionPriceSearchTest {
	@Test
	void modelKeywordFindsBrandAndTypeTogetherThroughPromotionPricePagination() throws Exception {
		try (var catalog = new Catalog()) {
			catalog.product(1, 11, "【漫步者】Z1 Air+真无线蓝牙耳机", "111.88", 2, 1);
			catalog.product(2, 11, "【漫步者】便携音箱", "79", 2, 1);
			catalog.product(3, 11, "【其他】无线耳机", "79", 2, 1);
			catalog.product(4, 11, "【漫步者】无线耳机二代", "139.00", 2, 1);
			catalog.product(5, 11, "【漫步者】无线耳机缺货", "79", 0, 1);
			catalog.product(6, 10, "【漫步者】无线耳机其他分类", "79", 2, 1);
			catalog.product(7, 11, "【漫步者】无线耳机下架", "79", 2, 0);
			catalog.product(8, 10, "【星河】R12 电纸阅读器", "299", 2, 1);
			catalog.product(9, 10, "【星河】平板", "299", 2, 1);
			catalog.product(10, 10, "iPhone 17 Pro Max", "3999", 2, 1);
			catalog.execute("UPDATE product SET description = '手机样本' WHERE id = 10");
			catalog.promotion(1, 2, null, "0.90", "0", 3, 1L, 1);
			var model = ChatClient.create(prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage(
					prompt.getUserMessage().getText().contains("预算110")
							? "{\"maxPrice\":110,\"sortBy\":\"price\",\"sortOrder\":\"asc\"}"
							: "{\"keyword\":\"漫步者耳机\",\"categoryId\":11,\"inStock\":true}")))));
			var search = new AiProductSearchService(model, new ObjectMapper(), catalog.categories, catalog.products);
			var filters = search.interpret("漫步者耳机", null).filters();
			assertEquals("漫步者耳机", filters.keyword());
			var controller = new ProductController(catalog.products, quietSearch());
			var page = controller.page(1, 1, filters.keyword(), filters.categoryId(), null, null,
					"price", "asc", true, true, null).getData();
			assertEquals(List.of(1L), ids(page.getRecords()));
			assertEquals(2, page.getTotal());
			assertEquals(List.of(4L), ids(catalog.page(2, 1, "漫步者耳机", 11L, null, null, "price", "asc", true).getRecords()));
			assertEquals(List.of(4L, 1L), ids(catalog.page(1, 10, "耳机 漫步者", 11L, null, null, "price", "desc", true).getRecords()));
			assertEquals(List.of(8L), ids(catalog.page(1, 10, "星河阅读器", null, null, null, null, null, true).getRecords()));
			assertEquals(0, catalog.page(1, 10, "星河耳机", null, null, null, null, null, true).getTotal());
			assertEquals(3, catalog.page(1, 10, "漫步者", 11L, null, null, null, null, true).getTotal());

			var revised = search.interpret("预算110元以内", filters).filters();
			assertEquals("漫步者耳机", revised.keyword());
			assertEquals(11L, revised.categoryId());
			assertTrue(revised.inStock());
			var budgetPage = controller.page(1, 10, revised.keyword(), revised.categoryId(), revised.minPrice(), revised.maxPrice(),
					revised.sortBy(), revised.sortOrder(), revised.inStock(), true, null).getData();
			assertEquals(List.of(1L), ids(budgetPage.getRecords()));
			var recommend = new AiSearchRecommendationService(search, catalog.products, null, new ObjectMapper());
			assertEquals(List.of(1L), recommend.recommend(revised, 1, 10, List.of(1L, 2L, 4L), "推荐一款").picks()
					.stream().map(AiSearchRecommendationService.Pick::productId).toList());

			assertEquals(0, controller.page(1, 10, "漫步者耳机", null, null, null,
					null, null, false, false, null).getData().getTotal());
			assertEquals(0, controller.page(1, 10, "手机", null, null, null,
					null, null, false, false, null).getData().getTotal());
			assertEquals(0, controller.page(1, 10, "手机壳", null, null, null,
					null, null, false, false, null).getData().getTotal());

			catalog.product(11, 11, "漫步者耳机 完整词", "149", 2, 1);
			assertEquals(List.of(11L), ids(catalog.page(1, 1, "漫步者耳机", 11L, null, null, "price", "asc", true).getRecords()));
			var emptyPage = catalog.page(2, 1, "漫步者耳机", 11L, null, null, "price", "asc", true);
			assertEquals(1, emptyPage.getTotal());
			assertEquals(List.of(), ids(emptyPage.getRecords()));
		}
	}

	@Test
	void assistantProductQueryUsesEffectivePriceForTheMatchingProduct() throws Exception {
		try (var catalog = new Catalog()) {
			catalog.product(1, 11, "【漫步者】Z1 Air+真无线蓝牙耳机", "111.88", 2, 1);
			catalog.promotion(1, 2, null, "0.90", "0", 3, 1L, 1);
			var context = new AiContextService(catalog.session.getMapper(ProductMapper.class), null, catalog.promotions,
					null, null, null, null, null, null);
			String exact = context.queryProduct("漫步者");
			assertAll(
					() -> assertTrue(exact.contains("100.69"), exact),
					() -> assertTrue(context.queryProduct("漫步者耳机").contains("100.69"))
			);
			var quoted = context.queryProduct("漫步者耳机");
			assertTrue(quoted.contains("标价 111.88 元，当前活动价 100.69 元"), quoted);
			assertTrue(quoted.contains("券后价以本人可用优惠券及结算预览为准"), quoted);
			catalog.execute("UPDATE promotion SET status = 0 WHERE id = 1");
			var regular = context.queryProduct("漫步者耳机");
			assertTrue(regular.contains("标价 111.88 元"), regular);
			assertFalse(regular.contains("活动价"), regular);
			catalog.promotion(2, 1, "200", null, "0", 3, 1L, 1);
			var free = context.queryProduct("漫步者耳机");
			assertTrue(free.matches("(?s).*活动价 0(?:\\.0+)? 元.*"), free);
			catalog.product(2, 11, "【漫步者】蓝牙运动耳机", "89", 1, 1);
			var multiple = context.queryProduct("漫步者耳机");
			assertTrue(multiple.contains("找到 2 件相关商品"), multiple);
			assertTrue(multiple.contains("运动耳机，标价 89.00 元"), multiple);
			assertTrue(context.queryProduct("陌生品牌耳机").contains("未找到"));
		}
	}

	private static SearchService quietSearch() {
		return (SearchService) Proxy.newProxyInstance(SearchService.class.getClassLoader(),
				new Class<?>[]{SearchService.class}, (proxy, method, args) -> {
					assertEquals("recordKeyword", method.getName());
					return null;
				});
	}
	@Test
	void budgetIncludesA3299ProductReducedTo2899() throws Exception {
		try (var catalog = new Catalog()) {
			catalog.product(1, 10, "示例手机", "3299.00", 1, 1);
			catalog.promotion(1, 1, "400", null, "3000", 3, 1L, 1);
			var maximum = new BigDecimal("3000");
			var regular = catalog.products.pageProducts(1, 10, "手机", 10L, null, null, maximum,
					"price", "asc", UserRoleConstants.ROLE_USER, true);
			assertEquals(0, regular.getTotal());
			var ai = new AiProductSearchService(null, new ObjectMapper(), catalog.categories, catalog.products);
			var model = ChatClient.create(prompt -> new ChatResponse(List.of(new Generation(
					new AssistantMessage("{\"picks\":[{\"number\":1}]}")))));
			var recommendation = new AiSearchRecommendationService(ai, catalog.products, model, new ObjectMapper());
			var filters = new AiProductSearchService.Filters("手机", 10L, null, maximum, true, "price", "asc");
			var result = recommendation.recommend(filters, 1, 10, List.of(1L), "3000 元以内的手机");
			assertEquals(List.of(1L), result.picks().stream().map(AiSearchRecommendationService.Pick::productId).toList());
			assertEquals(0, new BigDecimal("2899").compareTo(result.picks().getFirst().discountedPrice()));
			assertTrue(result.picks().getFirst().facts().contains("当前促销价 ¥2899，在 ¥3000 预算内"));
			assertEquals(0, catalog.page(1, 10, "手机", 10L, "3000", null, "price", "asc", true).getTotal());
			assertEquals(1, catalog.page(1, 10, "手机", 10L, "2899", "2899", "price", "asc", true).getTotal());
		}
	}

	@Test
	void sqlPricingAgreesWithProductionPromotionServiceAcrossScopesAndThresholds() throws Exception {
		try (var catalog = new Catalog()) {
			catalog.product(1, 10, "舍入", "10.70", 1, 1);
			catalog.product(2, 10, "门槛以下", "9.99", 1, 1);
			catalog.product(3, 11, "零元", "5.00", 1, 1);
			catalog.product(4, 11, "全场活动", "150.00", 1, 1);
			catalog.product(5, 10, "门槛相等", "10.00", 1, 1);
			catalog.product(6, 10, "多个活动", "20.00", 1, 1);
			catalog.promotion(1, 1, "10", null, "100", 1, null, 1);
			catalog.promotion(2, 2, null, "0.25", "10", 2, 10L, 1);
			catalog.promotion(3, 1, "20", null, "5", 3, 3L, 1);
			catalog.promotion(4, 1, "16", null, "20", 3, 6L, 1);
			catalog.promotion(5, 1, "999", null, "0", 1, null, 0);
			catalog.promotion(6, 1, "999", null, "0", 1, null, 1);
			catalog.promotion(7, 1, "999", null, "0", 1, null, 1);
			catalog.execute("UPDATE promotion SET start_time = TIMESTAMP '2098-01-01 00:00:00' WHERE id = 6");
			catalog.execute("UPDATE promotion SET end_time = TIMESTAMP '2001-01-01 00:00:00' WHERE id = 7");

			var page = catalog.page(1, 10, null, null, null, null, "price", "asc", true);
			assertEquals(6, page.getTotal());
			assertEquals(List.of(3L, 5L, 1L, 6L, 2L, 4L), ids(page.getRecords()));
			var products = catalog.session.getMapper(ProductMapper.class).selectList(null);
			var active = catalog.promotions.getActivePromotionList(List.of(1L, 2L, 3L, 4L, 5L, 6L), List.of(10L, 11L));
			for (ProductVO result : page.getRecords()) {
				var product = products.stream().filter(item -> item.getId().equals(result.getId())).findFirst().orElseThrow();
				var best = catalog.promotions.findBestPromotion(product, active);
				BigDecimal expected = catalog.promotions.calcDiscountedPrice(product.getPrice(), best);
				if (expected == null) assertNull(result.getDiscountedPrice());
				else assertEquals(0, expected.compareTo(result.getDiscountedPrice()), product.getName());
				assertEquals(best == null ? null : best.getName(), result.getPromotionName());
			}
			assertEquals(List.of(3L), ids(catalog.page(1, 10, null, null, "0", "0", null, null, true).getRecords()));
			assertEquals(List.of(1L), ids(catalog.page(1, 10, null, null, "2.68", "2.68", null, null, true).getRecords()));
		}
	}

	@Test
	void equalEffectivePriceUsesStablePagesAndPreservesQueryFilters() throws Exception {
		try (var catalog = new Catalog()) {
			catalog.product(1, 10, "甲手机", "200", 1, 1);
			catalog.product(2, 10, "乙手机", "100", 1, 1);
			catalog.product(3, 10, "丙手机", "250", 1, 1);
			catalog.product(4, 10, "无库存手机", "90", 0, 1);
			catalog.product(5, 10, "已下架手机", "90", 1, 0);
			catalog.product(6, 11, "其他分类手机", "90", 1, 1);
			catalog.product(7, 10, "平板", "90", 1, 1);
			catalog.promotion(1, 1, "100", null, "0", 3, 1L, 1);
			var searchEvents = new ArrayList<String>();
			var search = (SearchService) Proxy.newProxyInstance(SearchService.class.getClassLoader(),
					new Class<?>[]{SearchService.class}, (proxy, method, args) -> {
						assertEquals("recordKeyword", method.getName());
						searchEvents.add((String) args[0]);
						return null;
					});
			var controller = new ProductController(catalog.products, search);
			for (String order : List.of("asc", "desc")) {
				var found = new ArrayList<Long>();
				for (long current = 1; current <= 4; current++) {
					var result = controller.page(current, 1, "手机", 10L, null, null, "price", order, true, true, null).getData();
					assertEquals(3, result.getTotal());
					assertEquals(3, result.getPages());
					found.addAll(ids(result.getRecords()));
				}
				assertEquals("asc".equals(order) ? List.of(1L, 2L, 3L) : List.of(3L, 1L, 2L), found);
			}
			var regular = controller.page(1, 1, "手机", 10L, null, null, "price", "asc", true, false, null).getData();
			assertEquals(List.of(2L), ids(regular.getRecords()));
			assertEquals(9, searchEvents.size());
			assertTrue(searchEvents.stream().allMatch("手机"::equals));
			assertEquals(List.of(3L, 2L, 1L),
					ids(catalog.page(1, 10, "手机", 10L, null, null, "sales", "desc", true).getRecords()));
		}
	}

	@Test
	void recommendationRequeriesCurrentPageAfterThePromotionChanges() throws Exception {
		try (var catalog = new Catalog()) {
			catalog.product(1, 10, "甲手机", "3299", 1, 1);
			catalog.product(2, 10, "乙手机", "2999", 1, 1);
			catalog.product(3, 10, "丙手机", "3000", 1, 1);
			catalog.promotion(1, 1, "400", null, "0", 3, 1L, 1);
			var shown = catalog.page(1, 1, "手机", 10L, null, "3000", "price", "asc", true);
			assertEquals(List.of(1L), ids(shown.getRecords()));
			var mapper = new ObjectMapper();
			var ai = new AiProductSearchService(null, mapper, catalog.categories, catalog.products);
			var model = ChatClient.create(prompt -> {
				assertTrue(prompt.getUserMessage().getText().contains("\"effectivePrice\":2899"));
				assertFalse(prompt.getUserMessage().getText().contains("3299"));
				return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"picks\":[{\"number\":1}]}"))));
			});
			var filters = new AiProductSearchService.Filters("手机", 10L, null, new BigDecimal("3000"), true, "price", "asc");
			var service = new AiSearchRecommendationService(ai, catalog.products, model, mapper);
			assertEquals(1L, service.recommend(filters, 1, 1, List.of(1L, 3L), "找手机").picks().getFirst().productId());
			catalog.execute("UPDATE promotion SET status = 0 WHERE id = 1");
			assertTrue(service.recommend(filters, 1, 1, List.of(1L, 3L), "找手机").picks().isEmpty());
		}
	}

	@Test
	void examplesUseAvailableCategoriesAndBudgetsSupportedByTheSearchQuery() throws Exception {
		try (var catalog = new Catalog()) {
			var service = new AiProductSearchService(null, new ObjectMapper(), catalog.categories, catalog.products);
			assertEquals(List.of(), service.examples());
			catalog.product(1, 10, "甲手机", "3299", 1, 1);
			catalog.product(2, 10, "乙手机", "2999", 1, 1);
			catalog.product(3, 11, "耳机", "10", 1, 1);
			catalog.product(4, 10, "库存为零", "1", 0, 1);
			catalog.product(5, 10, "已下架", "1", 1, 0);
			catalog.product(6, 12, "停用分类商品", "1", 1, 1);
			catalog.promotion(1, 1, "400", null, "0", 3, 1L, 1);
			catalog.promotion(2, 1, "10", null, "0", 3, 3L, 1);
			assertEquals(List.of("帮我找 0 元以内有货的耳机", "帮我找 2899 元以内有货的手机"), service.examples());
			assertEquals(List.of(3L), ids(catalog.page(1, 10, null, 11L, null, "0", null, null, true).getRecords()));
			assertEquals(List.of(1L), ids(catalog.page(1, 10, null, 10L, null, "2899", null, null, true).getRecords()));
		}
	}

	@Test
	void defaultCategorySortUsesSalesDescendingInsteadOfListingTime() throws Exception {
		try (var catalog = new Catalog()) {
			catalog.product(1, 10, "旧款高销量", "99", 5, 1);
			catalog.product(2, 10, "新品低销量", "99", 5, 1);
			catalog.product(3, 10, "新品中销量", "99", 5, 1);
			catalog.execute("UPDATE product SET sales=40, created_at=TIMESTAMP '2026-01-01 00:00:00' WHERE id=1");
			catalog.execute("UPDATE product SET sales=5, created_at=TIMESTAMP '2026-03-01 00:00:00' WHERE id=2");
			catalog.execute("UPDATE product SET sales=20, created_at=TIMESTAMP '2026-02-01 00:00:00' WHERE id=3");
			var regular = catalog.products.pageProducts(1, 10, null, 10L, null, null, null,
					null, null, UserRoleConstants.ROLE_USER, false);
			assertEquals(List.of(1L, 3L, 2L), ids(regular.getRecords()));
			var promotion = catalog.page(1, 10, null, 10L, null, null, null, "asc", false);
			assertEquals(List.of(1L, 3L, 2L), ids(promotion.getRecords()));
			var explicitTime = catalog.products.pageProducts(1, 10, null, 10L, null, null, null,
					"time", "desc", UserRoleConstants.ROLE_USER, false);
			assertEquals(List.of(2L, 3L, 1L), ids(explicitTime.getRecords()));
		}
	}

	@Test
	void ordinaryPaginationKeepsStableTiesForBothRolesAndRetainsFiltering() throws Exception {
		try (var catalog = new Catalog()) {
			for (long id = 1; id <= 54; id++) {
				catalog.product(id, id <= 48 ? 10 : 11, "分页商品 " + id, "99", 5, 1);
			}
			catalog.execute("UPDATE product SET sales=20, created_at=TIMESTAMP '2026-01-01 00:00:00', updated_at=TIMESTAMP '2026-01-02 00:00:00'");
			catalog.execute("UPDATE product SET status=0 WHERE id=54");
			catalog.execute("UPDATE product SET price=150 WHERE MOD(id,3)=0");
			catalog.execute("UPDATE product SET sales=30 WHERE MOD(id,4)=0");
			catalog.execute("UPDATE product SET stock=8 WHERE MOD(id,5)=0");
			catalog.execute("UPDATE product SET created_at=TIMESTAMP '2026-02-01 00:00:00' WHERE MOD(id,6)=0");
			catalog.execute("UPDATE product SET updated_at=TIMESTAMP '2026-02-02 00:00:00' WHERE MOD(id,7)=0");
			for (int role : List.of(0, 1, 2)) {
				for (String sort : java.util.Arrays.asList(null, "time", "sales", "price", "stock", "id", "invalid")) {
					for (String direction : java.util.Arrays.asList(null, "ASC", "desc")) {
						for (Long category : java.util.Arrays.asList(null, 10L)) {
							verifyOrdinaryPages(catalog, role, sort, direction, category);
						}
					}
				}
			}
		}
	}

	private void verifyOrdinaryPages(Catalog catalog, int role, String sort, String direction, Long category) {
		long total = category != null ? 48 : role == 0 ? 53 : 54;
		String requestedSort = sort == null ? "" : sort;
		boolean userDefault = role == 0 && !List.of("price", "sales", "time", "created_at").contains(requestedSort);
		int groupDivisor = switch (requestedSort) {
			case "price" -> 3;
			case "sales" -> 4;
			case "time", "created_at" -> 6;
			case "stock" -> role == 0 ? 4 : 5;
			case "id" -> role == 0 ? 4 : 1;
			default -> role == 0 ? 4 : 6;
		};
		var expectedOrder = java.util.Comparator.<Long>comparingInt(id -> id % groupDivisor == 0 ? 1 : 0)
				.thenComparingLong(Long::longValue);
		if (userDefault || !"asc".equalsIgnoreCase(direction)) expectedOrder = expectedOrder.reversed();
		var expected = java.util.stream.LongStream.rangeClosed(1, total).boxed().sorted(expectedOrder).toList();
		var actual = new java.util.ArrayList<Long>();
		String context = "role=" + role + " sort=" + sort + " direction=" + direction + " category=" + category;
		for (long page = 1; page <= (total + 23) / 24; page++) {
			var data = catalog.products.pageProducts(page, 24, "分页商品", category, null, null, null, sort, direction, role, true);
			assertEquals(total, data.getTotal(), context);
			var pageIds = ids(data.getRecords());
			var repeat = catalog.products.pageProducts(page, 24, "分页商品", category, null, null, null, sort, direction, role, true);
			assertEquals(pageIds, ids(repeat.getRecords()), context);
			actual.addAll(pageIds);
		}
		assertEquals(total, actual.stream().distinct().count(), context);
		assertEquals(expected, actual, context);
	}

	private static List<Long> ids(List<ProductVO> products) {
		return products.stream().map(ProductVO::getId).toList();
	}

	private static final class Catalog implements AutoCloseable {
		final SqlSession session;
		final CategoryService categories;
		final ProductServiceImpl products;
		final PromotionServiceImpl promotions;

		Catalog() throws Exception {
			var source = new UnpooledDataSource("org.h2.Driver",
					"jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
			var configuration = new MybatisConfiguration(new Environment("test", new JdbcTransactionFactory(), source));
			configuration.setMapUnderscoreToCamelCase(true);
			configuration.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor());
			configuration.addMapper(ProductMapper.class);
			configuration.addMapper(PromotionMapper.class);
			session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession();
			execute("CREATE TABLE category(id BIGINT PRIMARY KEY, name VARCHAR(200))");
			execute("INSERT INTO category VALUES (10,'手机'),(11,'耳机')");
			execute("""
					CREATE TABLE product(id BIGINT PRIMARY KEY, category_id BIGINT, name VARCHAR(200), description VARCHAR(255),
					price DECIMAL(10,2), stock INTEGER, status INTEGER, cover_url VARCHAR(255), created_at TIMESTAMP,
					updated_at TIMESTAMP, has_spec INTEGER, sales INTEGER)
					""");
			execute("""
					CREATE TABLE promotion(id BIGINT PRIMARY KEY, name VARCHAR(200), type INTEGER,
					discount_amount DECIMAL(10,2), discount_rate DECIMAL(4,2), min_amount DECIMAL(10,2),
					scope INTEGER, scope_id BIGINT, status INTEGER, start_time TIMESTAMP, end_time TIMESTAMP,
					created_at TIMESTAMP, updated_at TIMESTAMP)
					""");
			Category category = new Category();
			category.setId(10L);
			category.setName("手机");
			Category headphones = new Category();
			headphones.setId(11L);
			headphones.setName("耳机");
			categories = (CategoryService) Proxy.newProxyInstance(CategoryService.class.getClassLoader(),
					new Class<?>[]{CategoryService.class}, (proxy, method, args) -> switch (method.getName()) {
						case "getCategoryNameMap" -> Map.of(10L, "手机", 11L, "耳机");
						case "selectList" -> List.of(category, headphones);
						default -> throw new AssertionError(method);
					});
			promotions = new PromotionServiceImpl(null, null, null);
			products = new ProductServiceImpl(categories, null, promotions, null, null, null);
			var mapper = ServiceImpl.class.getDeclaredField("baseMapper");
			mapper.setAccessible(true);
			mapper.set(promotions, session.getMapper(PromotionMapper.class));
			mapper.set(products, session.getMapper(ProductMapper.class));
		}

		PageResult<ProductVO> page(long current, long size, String keyword, Long category,
		                           String min, String max, String sort, String order, boolean inStock) {
			return products.pageProductsByPromotionPrice(current, size, keyword, category, decimal(min), decimal(max),
					sort, order, inStock);
		}

		void product(long id, long category, String name, String price, int stock, int status) throws SQLException {
			execute("INSERT INTO product VALUES (?,?,?,?,?,?,?,NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0,?)",
					id, category, name, "样本描述", new BigDecimal(price), stock, status, id);
		}

		void promotion(long id, int type, String discount, String rate, String threshold, int scope, Long scopeId,
		               int status) throws SQLException {
			execute("""
					INSERT INTO promotion VALUES (?,?,?,?,?,?,?,?,?,TIMESTAMP '2000-01-01 00:00:00',
					TIMESTAMP '2099-01-01 00:00:00',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
					""", id, "活动" + id, type, decimal(discount), decimal(rate), decimal(threshold), scope, scopeId, status);
		}

		private static BigDecimal decimal(String amount) {
			return amount == null ? null : new BigDecimal(amount);
		}

		void execute(String sql, Object... arguments) throws SQLException {
			try (var statement = session.getConnection().prepareStatement(sql)) {
				for (int i = 0; i < arguments.length; i++) statement.setObject(i + 1, arguments[i]);
				statement.executeUpdate();
			}
			session.clearCache();
		}

		@Override public void close() { session.close(); }
	}
}
