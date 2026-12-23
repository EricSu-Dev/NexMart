package com.nex.nexmart.service.ai;

import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.model.vo.product.BrowseHistoryVO;
import com.nex.nexmart.model.vo.product.FavoriteProductVO;
import com.nex.nexmart.service.intf.product.ProductBrowseHistoryService;
import com.nex.nexmart.service.intf.product.ProductFavoriteService;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiPersonalRecordServiceTest {
	private static final ZoneId SHOP_ZONE = ZoneId.of("Asia/Shanghai");

	@Test
	void favoritesPassTrimmedFiltersAndFormatRecordDetails() {
		List<Object> captured = new ArrayList<>();
		var favorite = new FavoriteProductVO();
		favorite.setProductId(11L);
		favorite.setName("降噪耳机");
		favorite.setPrice(new BigDecimal("299.00"));
		favorite.setDiscountedPrice(new BigDecimal("259.50"));
		favorite.setStock(8);
		favorite.setCreatedAt(LocalDateTime.of(2026, 12, 22, 9, 5));
		var favoriteService = favoritesProxy(captured, PageResult.of(List.of(favorite), 14, 1, 12));
		var service = new AiPersonalRecordService(favoriteService, unusedHistory());
		LocalDate today = LocalDate.now(SHOP_ZONE);
		String from = today.minusDays(3).toString();
		String through = today.minusDays(1).toString();

		String result = service.queryFavorites(7L, " 耳机 ", from, through);

		assertEquals(Arrays.asList(7L, 1, 12, "耳机", null, today.minusDays(3).atStartOfDay(),
				today.minusDays(1).plusDays(1).atStartOfDay()), captured);
		assertTrue(result.startsWith("符合条件的收藏商品共 14 件，以下列出最近收藏的 1 件："), result);
		assertTrue(result.contains("- 降噪耳机，标价 299 元，当前活动价 259.5 元，库存 8 件，收藏于 2026-12-22 09:05"), result);
		assertTrue(result.endsWith("其余收藏可在「我的收藏」页面查看。"), result);
	}

	@Test
	void favoritesWithoutFiltersQueryAllAndHandleEmptyStates() {
		List<Object> captured = new ArrayList<>();
		var service = new AiPersonalRecordService(favoritesProxy(captured, PageResult.of(List.of(), 0, 1, 12)), unusedHistory());

		assertEquals("你还没有收藏任何商品。", service.queryFavorites(7L, "  ", null, ""));
		assertEquals(Arrays.asList(7L, 1, 12, null, null, null, null), captured);

		captured.clear();
		var filtered = new AiPersonalRecordService(favoritesProxy(captured,
				PageResult.of(List.of(), 0, 1, 12)), unusedHistory());
		String empty = filtered.queryFavorites(7L, "耳机", null, null);
		assertTrue(empty.contains("关键词「耳机」"), empty);
	}

	@Test
	void browseHistoryFormatsLastViewedTimeAndEmptyStates() {
		List<Object> captured = new ArrayList<>();
		var viewed = new BrowseHistoryVO();
		viewed.setProductId(12L);
		viewed.setName("蓝牙耳机");
		viewed.setPrice(new BigDecimal("199.00"));
		viewed.setViewedAt(LocalDateTime.of(2026, 12, 23, 21, 30));
		var missingName = new BrowseHistoryVO();
		missingName.setViewedAt(LocalDateTime.of(2026, 12, 20, 8, 0));
		var historyService = historyProxy(captured, PageResult.of(List.of(viewed, missingName), 2, 1, 12));
		var service = new AiPersonalRecordService(unusedFavorites(), historyService);
		LocalDate today = LocalDate.now(SHOP_ZONE);
		String date = today.minusDays(1).toString();

		String result = service.queryBrowseHistory(7L, "", date, date);

		assertEquals(Arrays.asList(7L, 1, 12, null, null, today.minusDays(1).atStartOfDay(), today.atStartOfDay()), captured);
		assertTrue(result.startsWith("符合条件的浏览记录共 2 条："), result);
		assertTrue(result.contains("- 蓝牙耳机，标价 199 元，最后浏览于 2026-12-23 21:30"), result);
		assertTrue(result.contains("- 商品信息暂不可用，最后浏览于 2026-12-20 08:00"), result);
		assertTrue(!result.contains("其余浏览记录"));

		String empty = new AiPersonalRecordService(unusedFavorites(),
				historyProxy(new ArrayList<>(), PageResult.of(List.of(), 0, 1, 12))).queryBrowseHistory(7L, null, null, null);
		assertEquals("你暂时没有商品浏览记录。", empty);
	}

	@Test
	void invalidFiltersAreRejected() {
		var service = new AiPersonalRecordService(unusedFavorites(), unusedHistory());
		LocalDate today = LocalDate.now(SHOP_ZONE);
		assertThrows(IllegalArgumentException.class, () -> service.queryFavorites(7L, "a".repeat(101), null, null));
		assertThrows(IllegalArgumentException.class, () -> service.queryFavorites(7L, null, "2026/12/01", null));
		assertThrows(IllegalArgumentException.class, () -> service.queryFavorites(7L, null, "0999-01-01", null));
		assertThrows(IllegalArgumentException.class, () -> service.queryFavorites(7L, null, today.plusDays(1).toString(), null));
		assertThrows(IllegalArgumentException.class, () -> service.queryBrowseHistory(7L, null, today.toString(),
				today.minusDays(1).toString()));
	}

	private static ProductFavoriteService favoritesProxy(List<Object> captured, PageResult<FavoriteProductVO> page) {
		return (ProductFavoriteService) Proxy.newProxyInstance(ProductFavoriteService.class.getClassLoader(),
				new Class<?>[]{ProductFavoriteService.class}, (proxy, method, args) -> {
					assertEquals("getFavoritePage", method.getName());
					captured.addAll(Arrays.asList(args));
					return page;
				});
	}

	private static ProductBrowseHistoryService historyProxy(List<Object> captured, PageResult<BrowseHistoryVO> page) {
		return (ProductBrowseHistoryService) Proxy.newProxyInstance(ProductBrowseHistoryService.class.getClassLoader(),
				new Class<?>[]{ProductBrowseHistoryService.class}, (proxy, method, args) -> {
					assertEquals("getHistoryPage", method.getName());
					captured.addAll(Arrays.asList(args));
					return page;
				});
	}

	private static ProductFavoriteService unusedFavorites() {
		return (ProductFavoriteService) Proxy.newProxyInstance(ProductFavoriteService.class.getClassLoader(),
				new Class<?>[]{ProductFavoriteService.class}, (proxy, method, args) -> {
					throw new AssertionError("unexpected favorite query: " + method.getName());
				});
	}

	private static ProductBrowseHistoryService unusedHistory() {
		return (ProductBrowseHistoryService) Proxy.newProxyInstance(ProductBrowseHistoryService.class.getClassLoader(),
				new Class<?>[]{ProductBrowseHistoryService.class}, (proxy, method, args) -> {
					throw new AssertionError("unexpected history query: " + method.getName());
				});
	}
}