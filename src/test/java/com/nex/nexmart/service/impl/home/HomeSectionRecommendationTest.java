package com.nex.nexmart.service.impl.home;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nex.nexmart.mapper.HomeRecommendationFeedbackMapper;
import com.nex.nexmart.mapper.ProductBrowseHistoryMapper;
import com.nex.nexmart.mapper.ProductFavoriteMapper;
import com.nex.nexmart.mapper.base.HomeSectionItemMapper;
import com.nex.nexmart.mapper.base.HomeSectionMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.PromotionMapper;
import com.nex.nexmart.mapper.base.ReviewMapper;
import com.nex.nexmart.controller.user.home.UserHomeSectionController;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.impl.PromotionServiceImpl;
import com.nex.nexmart.service.ai.AiHomeRecommendationService;
import com.nex.nexmart.service.impl.product.ProductServiceImpl;
import com.nex.nexmart.service.intf.CategoryService;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static com.nex.nexmart.service.intf.home.HomeSectionService.PreferenceSignal.*;
import static com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationSource.*;
import static com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationFeedbackReason.*;

class HomeSectionRecommendationTest {
	@Test
	void accountsWithOppositeFavoritesGetDifferentFirstProducts() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 0, 1);
			shop.product(2, 20, 0, 0, 1);
			shop.product(3, 10, 2, 1, 1);
			shop.product(4, 20, 2, 1, 1);
			shop.product(5, 30, 1000000, 1, 1);
			shop.execute("INSERT INTO product_favorite VALUES (1,7,1,CURRENT_TIMESTAMP),(2,8,2,CURRENT_TIMESTAMP)");
			assertEquals(List.of(3L, 5L), ids(shop.home.getRecommendations(7L).items()));
			assertEquals(List.of(4L, 5L), ids(shop.home.getRecommendations(8L).items()));
			assertEquals(List.of(5L, 4L), ids(shop.home.getRecommendations(9L).items()));
			var basis = shop.home.getRecommendations(7L).basisByProductId();
			assertEquals(PERSONALIZED, basis.get(3L).source());
			assertEquals(List.of(FAVORITE), basis.get(3L).signals());
			assertEquals(POPULAR, basis.get(5L).source());
			var reasons = new AiHomeRecommendationService(shop.home, null, new ObjectMapper(), new CategoryRepurchasePolicy(), null);
			assertTrue(reasons.explain(7L, 3L, false).facts().getFirst().contains("当前收藏"));
			assertTrue(reasons.explain(7L, 5L, false).facts().getFirst().contains("热门推荐"));
			assertThrows(BusinessException.class, () -> reasons.explain(7L, 4L, false));
			var guest = new UserHomeSectionController(shop.home).getPublicHome().getData();
			assertEquals(List.of(5L, 4L), ids(guest.getRecommendations()));
			assertFalse(guest.isPersonalizedRecommendations());
			assertTrue(shop.home.getHome(7L).isPersonalizedRecommendations());
			assertFalse(shop.home.getHome(9L).isPersonalizedRecommendations());
		}
	}

	@Test
	void browsingUsesDistinctRecentProductsAndStableTies() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 0, 1);
			shop.product(2, 20, 0, 0, 1);
			shop.product(3, 20, 0, 0, 1);
			shop.product(4, 10, 0, 1, 1);
			shop.product(5, 20, 0, 1, 1);
			shop.product(6, 20, 0, 1, 1);
			shop.product(7, 30, 999999, 1, 1);
			shop.execute("""
					INSERT INTO product_browse_history VALUES
					(1,7,1,CURRENT_TIMESTAMP),(2,7,1,CURRENT_TIMESTAMP),(3,7,1,CURRENT_TIMESTAMP),
					(4,7,2,CURRENT_TIMESTAMP),(5,7,3,CURRENT_TIMESTAMP),
					(6,7,7,TIMESTAMP '2000-01-01 00:00:00'),(7,8,7,CURRENT_TIMESTAMP)
					""");
			var recommended = shop.home.getRecommendations(7L);
			assertEquals(List.of(6L, 5L), ids(recommended.items()));
			assertEquals(List.of(BROWSE), recommended.basisByProductId().get(6L).signals());
			assertEquals(PERSONALIZED, recommended.basisByProductId().get(5L).source());
		}
	}

	@Test
	void normalizesSalesBeforeComparingCandidatesWithDifferentBehaviorSignals() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 0, 1);
			shop.product(2, 10, 20000, 1, 1);
			shop.product(3, 20, 0, 0, 1);
			shop.product(4, 20, 100000, 1, 1);
			shop.execute("INSERT INTO `order` VALUES (1,7,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
			shop.execute("INSERT INTO order_item VALUES (1,1,1)");
			shop.execute("INSERT INTO product_favorite VALUES (1,7,3,CURRENT_TIMESTAMP)");
			var results = shop.home.getRecommendations(7L);
			// 购买分类 40 + 15×0.2 = 43，收藏分类 25 + 15×1 = 40。
			assertEquals(List.of(2L, 4L), ids(results.items()));
			assertEquals(List.of(PURCHASE), results.basisByProductId().get(2L).signals());
			assertEquals(List.of(FAVORITE), results.basisByProductId().get(4L).signals());
		}
	}

	@Test
	void onlyRecentCompletedNonRefundedPurchasesSupplySignalsAndExclusions() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 999999, 1, 1);
			shop.product(2, 10, 0, 1, 1);
			shop.product(3, 20, 0, 0, 1);
			shop.product(4, 20, 500000, 1, 1);
			shop.product(5, 30, 0, 0, 1);
			shop.product(6, 30, 100, 1, 1);
			shop.product(7, 30, 0, 0, 1);
			shop.execute("""
					INSERT INTO `order` VALUES (1,7,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
					(2,7,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),(3,7,4,NULL,TIMESTAMP '2000-01-01 00:00:00'),
					(4,7,2,NULL,CURRENT_TIMESTAMP),(5,8,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)
					""");
			shop.execute("INSERT INTO order_item VALUES (1,1,1),(2,2,3),(3,3,5),(4,4,7),(5,5,4)");
			shop.execute("INSERT INTO return_order VALUES (1,2,4)");
			var purchased = shop.session.getMapper(OrderItemMapper.class).selectRecentPurchasedProductIds(7L, 4, 4,
					LocalDateTime.now().minusDays(90));
			assertEquals(List.of(1L), purchased);
			var result = shop.home.getRecommendations(7L);
			assertEquals(List.of(2L, 4L), ids(result.items()));
			assertEquals(PURCHASE_HISTORY, result.basisByProductId().get(2L).source());
			assertEquals(POPULAR, result.basisByProductId().get(4L).source());

			shop.execute("INSERT INTO product_favorite VALUES (1,7,2,CURRENT_TIMESTAMP)");
			var mixed = shop.home.getRecommendations(7L).basisByProductId().get(2L);
			assertEquals(List.of(PURCHASE, FAVORITE), mixed.signals());
			assertEquals(PERSONALIZED, mixed.source());
			var reason = new AiHomeRecommendationService(shop.home, null, new ObjectMapper(), new CategoryRepurchasePolicy(), null).explain(7L, 2L, false);
			assertTrue(reason.facts().get(0).contains("近期已完成购买"));
			assertTrue(reason.facts().get(1).contains("当前收藏"));
		}
	}

	@Test
	void priceFeedbackUsesCurrentPromotionPriceAndUpdatesTheSameRow() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 0, 1);
			shop.product(2, 10, 100, 1, 1);
			shop.product(3, 10, 90, 1, 1);
			shop.product(4, 10, 60, 1, 1);
			shop.product(5, 10, 85, 1, 1);
			shop.execute("UPDATE product SET price = 80 WHERE id = 4");
			shop.execute("""
					INSERT INTO promotion VALUES (1,'减20',1,20,NULL,0,3,5,1,
					TIMESTAMP '2000-01-01 00:00:00',TIMESTAMP '2099-01-01 00:00:00',NULL,NULL)
					""");
			shop.execute("INSERT INTO product_favorite VALUES (1,7,1,CURRENT_TIMESTAMP)");
			assertEquals(List.of(2L, 3L), ids(shop.home.getHome(7L).getRecommendations()));
			assertThrows(BusinessException.class, () -> shop.home.submitRecommendationFeedback(7L, 4L, PRICE_TOO_HIGH));
			shop.home.submitRecommendationFeedback(7L, 2L, PRICE_TOO_HIGH);
			assertEquals(List.of(5L, 4L), ids(shop.home.getHome(7L).getRecommendations()));
			assertEquals(List.of(2L, 3L), ids(shop.home.getHome(8L).getRecommendations()));
			shop.home.submitRecommendationFeedback(7L, 2L, OTHER);
			assertEquals(List.of(3L, 5L), ids(shop.home.getHome(7L).getRecommendations()));
			var rows = shop.session.getMapper(HomeRecommendationFeedbackMapper.class).selectUserFeedback(7L);
			assertEquals(List.of(new HomeRecommendationFeedbackMapper.Feedback(2L, "OTHER")), rows);
		}
	}

	@Test
	void notInterestedLowersTheCategoryWithoutChangingOtherReasons() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 0, 1);
			shop.product(2, 20, 0, 0, 1);
			shop.product(3, 10, 100, 1, 1);
			shop.product(4, 10, 90, 1, 1);
			shop.product(5, 20, 80, 1, 1);
			shop.execute("INSERT INTO product_favorite VALUES (1,7,1,CURRENT_TIMESTAMP),(2,7,2,CURRENT_TIMESTAMP)");
			assertEquals(List.of(3L, 4L), ids(shop.home.getRecommendations(7L).items()));
			shop.home.submitRecommendationFeedback(7L, 3L, NOT_INTERESTED);
			assertEquals(List.of(5L, 4L), ids(shop.home.getRecommendations(7L).items()));
			shop.home.submitRecommendationFeedback(7L, 3L, ALREADY_OWNED);
			assertEquals(List.of(4L, 5L), ids(shop.home.getRecommendations(7L).items()));
		}
	}

	@Test
	void distinctPriceVotesFilterGuestPersonalFallbackAndManualRecommendationsOnly() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 0, 1);
			shop.product(2, 10, 2, 1, 1);
			shop.product(3, 20, 100, 1, 1);
			shop.product(4, 30, 3, 1, 1);
			shop.section(1, true, 1, true);
			shop.execute("INSERT INTO product_favorite VALUES (1,7,1,CURRENT_TIMESTAMP)");
			for (long user = 10; user < 14; user++) shop.home.submitRecommendationFeedback(user, 3L, PRICE_TOO_HIGH);
			shop.home.submitRecommendationFeedback(10L, 3L, PRICE_TOO_HIGH);
			assertEquals(List.of(2L, 3L), ids(shop.home.getRecommendations(7L).items()));
			assertEquals(List.of(3L, 4L), ids(shop.home.getHome(null).getRecommendations()));
			shop.home.submitRecommendationFeedback(14L, 3L, PRICE_TOO_HIGH);
			assertEquals(List.of(2L, 4L), ids(shop.home.getRecommendations(7L).items()));
			assertEquals(List.of(4L, 2L), ids(shop.home.getHome(null).getRecommendations()));
			assertEquals(List.of(3L), ids(shop.home.getHome(null).getHotSales()));

			shop.execute("UPDATE home_section SET auto_mode=0 WHERE section_type=3");
			shop.item(31, 3, 3, 1);
			shop.item(32, 3, 2, 2);
			assertEquals(List.of(3L, 2L), ids(shop.home.getItems(3)));
			assertEquals(List.of(2L), ids(shop.home.getHome(null).getRecommendations()));
			assertEquals(MANUAL, shop.home.getRecommendations(7L).basisByProductId().get(2L).source());
			assertFalse(shop.home.getHome(7L).isPersonalizedRecommendations());
			shop.home.submitRecommendationFeedback(14L, 3L, NOT_NEEDED_NOW);
			assertEquals(List.of(3L, 2L), ids(shop.home.getHome(null).getRecommendations()));
		}
	}

	@Test
	void manualModulesKeepConfiguredItemsAndRestoreThemInOriginalPosition() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 10, 1, 0);
			shop.product(2, 10, 9, 0, 2);
			shop.product(3, 10, 8, 0, 1);
			shop.product(4, 10, 0, 1, 1);
			shop.product(5, 10, 100, 1, 1);
			shop.section(1, false, 2, true);
			shop.section(2, false, 2, true);
			shop.execute("UPDATE home_section SET auto_mode=0 WHERE section_type=3");
			for (int type = 1; type <= 3; type++) {
				for (int sort = 1; sort <= 4; sort++) shop.item(type * 10L + sort, type, sort, sort);
				var configured = shop.home.getItems(type);
				assertEquals(List.of(1L, 2L, 3L, 4L), ids(configured));
				assertEquals(List.of(0, 2, 1, 1), configured.stream().map(ProductVO::getStatus).toList());
				assertEquals(type * 10L + 1, configured.getFirst().getItemId());
			}
			var before = shop.home.getHome(null);
			assertEquals(List.of(4L), ids(before.getHotSales()));
			assertEquals(List.of(4L), ids(before.getNewArrivals()));
			assertEquals(List.of(4L), ids(before.getRecommendations()));
			shop.execute("UPDATE product SET status=1,stock=2 WHERE id IN(1,2,3)");
			var after = shop.home.getHome(7L);
			assertEquals(List.of(1L, 2L, 3L, 4L), ids(after.getHotSales()));
			assertEquals(List.of(1L, 2L, 3L, 4L), ids(after.getNewArrivals()));
			assertEquals(List.of(1L, 2L, 3L, 4L), ids(after.getRecommendations()));
			assertEquals(31L, after.getRecommendations().getFirst().getItemId());
			assertFalse(after.isPersonalizedRecommendations());
			shop.execute("UPDATE home_section SET status=0");
			var disabled = new ObjectMapper().valueToTree(shop.home.getHome(null));
			for (String key : List.of("hotSales", "newArrivals", "recommendations")) {
				assertTrue(disabled.path(key).isArray());
				assertTrue(disabled.path(key).isEmpty());
			}
		}
	}

	@Test
	void highRepurchaseCategoryKeepsPurchasedProductWhileDurableCategoryFades() throws Exception {
		try (var shop = new Shop()) {
			shop.category(40, "食品零食");
			shop.category(50, "数码电子");
			shop.category(60, "图书文具");
			shop.product(1, 40, 0, 1, 1);
			shop.product(2, 40, 0, 1, 1);
			shop.product(3, 50, 100, 1, 1);
			shop.product(4, 50, 0, 1, 1);
			shop.product(5, 60, 0, 1, 1);
			shop.execute("INSERT INTO `order` VALUES (1,7,4,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
			shop.execute("INSERT INTO order_item VALUES (1,1,1),(2,1,3)");

			var result = shop.home.getHome(7L);
			// 零食买完后同款仍在推荐里，数码买完后该分类不再作为偏好来源把推荐位占满
			assertEquals(List.of(2L, 1L), ids(result.getRecommendations()));
			assertEquals(PURCHASE_HISTORY, shop.home.getRecommendations(7L).basisByProductId().get(1L).source());
			var reason = new AiHomeRecommendationService(shop.home, null, new ObjectMapper(), new CategoryRepurchasePolicy(), null)
					.explain(7L, 1L, false);
			assertTrue(reason.facts().stream().anyMatch(fact -> fact.contains("高复购分类")));
			assertTrue(reason.facts().stream().anyMatch(fact -> fact.contains("近 90 天内已购买过这款商品")));
			assertTrue(reason.facts().stream().noneMatch(fact -> fact.contains("有货")));
		}
	}

	@Test
	void ratingSmoothingRewardsHighRatingsAndPenalizesLowRatings() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 1, 1);
			shop.product(2, 10, 0, 1, 1);
			shop.product(3, 10, 0, 1, 1);
			shop.execute("INSERT INTO product_favorite VALUES (1,7,1,CURRENT_TIMESTAMP)");
			shop.execute("UPDATE home_section SET auto_limit=3 WHERE section_type=3");
			for (int i = 1; i <= 10; i++) shop.review(i, 2, 5);
			for (int i = 11; i <= 13; i++) shop.review(i, 3, 1);

			// 10 条 5 星平滑后约 4.67 分（+7.78）；3 条 1 星平滑后约 2.88 分（-4.17）；无评价 0 分
			assertEquals(List.of(2L, 1L, 3L), ids(shop.home.getRecommendations(7L).items()));
			var reason = new AiHomeRecommendationService(shop.home, null, new ObjectMapper(), new CategoryRepurchasePolicy(), null)
					.explain(7L, 2L, false);
			assertTrue(reason.facts().stream().anyMatch(fact -> fact.contains("站内评分 5.0 分（共 10 条评价）")));
		}
	}

	@Test
	void categoryBehaviorCountsAppearOnlyWhenMoreThanOne() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 0, 1, 1);
			shop.product(2, 10, 0, 1, 1);
			shop.product(3, 10, 0, 1, 1);
			shop.execute("UPDATE home_section SET auto_limit=3 WHERE section_type=3");
			shop.execute("INSERT INTO product_favorite VALUES (1,7,1,CURRENT_TIMESTAMP),(2,7,2,CURRENT_TIMESTAMP)");
			shop.execute("INSERT INTO product_browse_history VALUES (1,7,3,CURRENT_TIMESTAMP)");

			var reason = new AiHomeRecommendationService(shop.home, null, new ObjectMapper(), new CategoryRepurchasePolicy(), null)
					.explain(7L, 1L, false);

			assertTrue(reason.facts().contains("这款商品与当前收藏的商品同属「耳机」分类。"));
			assertTrue(reason.facts().contains("你当前收藏了 2 件「耳机」分类的商品。"));
			// 浏览同类只有 1 件，不额外输出数量说明
			assertTrue(reason.facts().stream().noneMatch(fact -> fact.contains("最近 30 天你浏览过")));
		}
	}

	@Test
	void automaticMerchandisingUsesCreatedAtAndRequiresStock() throws Exception {
		try (var shop = new Shop()) {
			shop.product(1, 10, 100, 1, 1);
			shop.product(2, 10, 50, 1, 1);
			shop.product(3, 10, 30, 1, 1);
			shop.product(4, 10, 99999, 0, 1);
			shop.product(5, 10, 99999, 1, 0);
			shop.execute("UPDATE product SET created_at=TIMESTAMP '2000-01-01 00:00:00',updated_at=CURRENT_TIMESTAMP WHERE id=1");
			shop.execute("UPDATE product SET created_at=TIMESTAMP '2020-01-01 00:00:00' WHERE id IN (2,3)");
			shop.section(1, true, 2, true);
			shop.section(2, true, 2, true);
			var reply = shop.home.getHome(null);
			assertEquals(List.of(1L, 2L), ids(reply.getHotSales()));
			assertEquals(List.of(3L, 2L), ids(reply.getNewArrivals()));
		}
	}

	private static List<Long> ids(List<ProductVO> products) {
		return products.stream().map(ProductVO::getId).toList();
	}

	private static final class Shop implements AutoCloseable {
		final SqlSession session;
		final HomeSectionServiceImpl home;
		final Map<Long, String> categoryNames = new java.util.HashMap<>(Map.of(10L, "耳机", 20L, "键盘", 30L, "手机"));

		Shop() throws Exception {
			var source = new UnpooledDataSource("org.h2.Driver",
					"jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
			var config = new MybatisConfiguration(new Environment("test", new JdbcTransactionFactory(), source));
			config.setMapUnderscoreToCamelCase(true);
			config.addMapper(HomeSectionMapper.class);
			config.addMapper(HomeSectionItemMapper.class);
			config.addMapper(ProductMapper.class);
			config.addMapper(PromotionMapper.class);
			config.addMapper(ProductFavoriteMapper.class);
			config.addMapper(ProductBrowseHistoryMapper.class);
			config.addMapper(OrderItemMapper.class);
			config.addMapper(HomeRecommendationFeedbackMapper.class);
			config.addMapper(ReviewMapper.class);
			session = new MybatisSqlSessionFactoryBuilder().build(config).openSession();
			execute("CREATE TABLE home_section(id BIGINT PRIMARY KEY, section_type INT, auto_mode INT, auto_limit INT, status INT, created_at TIMESTAMP, updated_at TIMESTAMP)");
			execute("INSERT INTO home_section VALUES (3,3,1,2,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
			execute("CREATE TABLE home_section_item(id BIGINT PRIMARY KEY, section_type INT, product_id BIGINT, sort INT)");
			execute("""
					CREATE TABLE product(id BIGINT PRIMARY KEY, category_id BIGINT, name VARCHAR(200), description VARCHAR(200),
					price DECIMAL(10,2), stock INT, status INT, cover_url VARCHAR(255), created_at TIMESTAMP,
					updated_at TIMESTAMP, has_spec INT, sales INT)
					""");
			execute("""
					CREATE TABLE promotion(id BIGINT PRIMARY KEY, name VARCHAR(64), type INT, discount_amount DECIMAL(10,2),
					discount_rate DECIMAL(4,2), min_amount DECIMAL(10,2), scope INT, scope_id BIGINT, status INT,
					start_time TIMESTAMP, end_time TIMESTAMP, created_at TIMESTAMP, updated_at TIMESTAMP)
					""");
			execute("CREATE TABLE product_favorite(id BIGINT PRIMARY KEY, user_id BIGINT, product_id BIGINT, created_at TIMESTAMP)");
			execute("CREATE TABLE product_browse_history(id BIGINT PRIMARY KEY, user_id BIGINT, product_id BIGINT, viewed_at TIMESTAMP)");
			execute("""
					CREATE TABLE `order`(id BIGINT PRIMARY KEY, user_id BIGINT, status INT, complete_time TIMESTAMP, created_at TIMESTAMP)
					""");
			execute("CREATE TABLE order_item(id BIGINT PRIMARY KEY, order_id BIGINT, product_id BIGINT)");
			execute("CREATE TABLE return_order(id BIGINT PRIMARY KEY, order_item_id BIGINT, status INT)");
			execute("""
					CREATE TABLE home_recommendation_feedback(product_id BIGINT, user_id BIGINT, reason VARCHAR(32),
					updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, PRIMARY KEY(product_id,user_id))
					""");
			execute("CREATE TABLE review(id BIGINT PRIMARY KEY, product_id BIGINT, rating INT)");
			var categories = (CategoryService) Proxy.newProxyInstance(CategoryService.class.getClassLoader(),
					new Class<?>[]{CategoryService.class}, (proxy, method, args) -> {
						assertEquals("getCategoryNameMap", method.getName());
						List<Long> ids = mapList(args[0]);
						Map<Long, String> result = new java.util.HashMap<>();
						for (Long id : ids) if (categoryNames.containsKey(id)) result.put(id, categoryNames.get(id));
						return result;
					});
			var promotions = mapper(new PromotionServiceImpl(null, null, null), PromotionMapper.class);
			var products = mapper(new ProductServiceImpl(categories, null, promotions, null, null, null), ProductMapper.class);
			var items = mapper(new HomeSectionItemServiceImpl(), HomeSectionItemMapper.class);
			var feedback = session.getMapper(HomeRecommendationFeedbackMapper.class);
			var ranking = new HomeRecommendationService(products, session.getMapper(ProductMapper.class),
					session.getMapper(OrderItemMapper.class), session.getMapper(ProductFavoriteMapper.class),
					session.getMapper(ProductBrowseHistoryMapper.class), feedback, promotions,
					categories, session.getMapper(ReviewMapper.class), new CategoryRepurchasePolicy());
			home = mapper(new HomeSectionServiceImpl(items, products, categories, null, promotions, ranking, feedback),
					HomeSectionMapper.class);
		}

		private <T> T mapper(T service, Class<?> mapperType) throws Exception {
			var field = ServiceImpl.class.getDeclaredField("baseMapper");
			field.setAccessible(true);
			field.set(service, session.getMapper(mapperType));
			return service;
		}

		void product(long id, long category, int sales, int stock, int status) throws SQLException {
			execute("INSERT INTO product VALUES (?,?,?,'描述',100,?,?,NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,0,?)",
					id, category, "商品" + id, stock, status, sales);
		}

		void section(int type, boolean auto, int limit, boolean enabled) throws SQLException {
			execute("INSERT INTO home_section VALUES (?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
					type, type, auto ? 1 : 0, limit, enabled ? 1 : 0);
		}

		void item(long id, int type, long productId, int sort) throws SQLException {
			execute("INSERT INTO home_section_item VALUES (?,?,?,?)", id, type, productId, sort);
		}

		void category(long id, String name) {
			categoryNames.put(id, name);
		}

		void review(long id, long productId, int rating) throws SQLException {
			execute("INSERT INTO review VALUES (?,?,?)", id, productId, rating);
		}

		@SuppressWarnings("unchecked")
		private static List<Long> mapList(Object value) {
			return (List<Long>) value;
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
