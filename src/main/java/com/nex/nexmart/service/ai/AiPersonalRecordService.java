package com.nex.nexmart.service.ai;

import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.model.vo.product.BrowseHistoryVO;
import com.nex.nexmart.model.vo.product.FavoriteProductVO;
import com.nex.nexmart.service.intf.product.ProductBrowseHistoryService;
import com.nex.nexmart.service.intf.product.ProductFavoriteService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/** 只读查询本人收藏与商品浏览记录，供 AI 助手工具调用。 */
@Service
@RequiredArgsConstructor
public class AiPersonalRecordService {
	static final ZoneId SHOP_ZONE = ZoneId.of("Asia/Shanghai");
	static final int RESULT_LIMIT = 12;
	private static final int KEYWORD_LIMIT = 100;
	private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

	private final ProductFavoriteService favoriteService;
	private final ProductBrowseHistoryService historyService;

	public String queryFavorites(Long userId, String keyword, String fromDate, String throughDate) {
		Filters filters = Filters.of(keyword, fromDate, throughDate, LocalDate.now(SHOP_ZONE));
		PageResult<FavoriteProductVO> page = favoriteService.getFavoritePage(userId, 1, RESULT_LIMIT,
				filters.keyword(), null, startOf(filters.from()), startOfNextDay(filters.through()));
		List<FavoriteProductVO> records = page == null || page.getRecords() == null ? List.of() : page.getRecords();
		long total = page == null ? 0 : page.getTotal();
		if (records.isEmpty()) {
			return filters.any() ? "你的收藏中没有找到符合条件的商品（" + filters.describe("收藏日期") + "）。"
					: "你还没有收藏任何商品。";
		}
		StringBuilder answer = new StringBuilder(filters.any() ? "符合条件的收藏商品共 " : "你的收藏商品共 ")
				.append(total).append(" 件");
		answer.append(records.size() < total ? "，以下列出最近收藏的 " + records.size() + " 件：" : "：");
		for (FavoriteProductVO item : records) {
			answer.append("\n- ").append(name(item.getName()));
			appendPrice(answer, item.getPrice(), item.getDiscountedPrice());
			if (item.getStock() != null) answer.append("，库存 ").append(item.getStock()).append(" 件");
			if (item.getCreatedAt() != null) answer.append("，收藏于 ").append(item.getCreatedAt().format(DATE_TIME));
		}
		if (total > records.size()) answer.append("\n其余收藏可在「我的收藏」页面查看。");
		return answer.toString();
	}

	public String queryBrowseHistory(Long userId, String keyword, String fromDate, String throughDate) {
		Filters filters = Filters.of(keyword, fromDate, throughDate, LocalDate.now(SHOP_ZONE));
		PageResult<BrowseHistoryVO> page = historyService.getHistoryPage(userId, 1, RESULT_LIMIT,
				filters.keyword(), null, startOf(filters.from()), startOfNextDay(filters.through()));
		List<BrowseHistoryVO> records = page == null || page.getRecords() == null ? List.of() : page.getRecords();
		long total = page == null ? 0 : page.getTotal();
		if (records.isEmpty()) {
			return filters.any() ? "你的浏览记录中没有找到符合条件的商品（" + filters.describe("最后浏览日期") + "）。"
					: "你暂时没有商品浏览记录。";
		}
		StringBuilder answer = new StringBuilder(filters.any() ? "符合条件的浏览记录共 " : "你的浏览记录共 ")
				.append(total).append(" 条");
		answer.append(records.size() < total ? "，以下列出最近浏览的 " + records.size() + " 条：" : "：");
		for (BrowseHistoryVO item : records) {
			answer.append("\n- ").append(name(item.getName()));
			appendPrice(answer, item.getPrice(), item.getDiscountedPrice());
			if (item.getViewedAt() != null) answer.append("，最后浏览于 ").append(item.getViewedAt().format(DATE_TIME));
		}
		if (total > records.size()) answer.append("\n其余浏览记录可在「浏览记录」页面查看。");
		return answer.toString();
	}

	private static LocalDateTime startOf(LocalDate date) {
		return date == null ? null : date.atStartOfDay();
	}

	private static LocalDateTime startOfNextDay(LocalDate date) {
		return date == null ? null : date.plusDays(1).atStartOfDay();
	}

	private static String name(String name) {
		return StringUtils.hasText(name) ? name : "商品信息暂不可用";
	}

	private static void appendPrice(StringBuilder answer, BigDecimal price, BigDecimal discountedPrice) {
		if (price != null) answer.append("，标价 ").append(money(price)).append(" 元");
		if (discountedPrice != null) answer.append("，当前活动价 ").append(money(discountedPrice)).append(" 元");
	}

	private static String money(BigDecimal amount) {
		return amount.stripTrailingZeros().toPlainString();
	}

	private record Filters(String keyword, LocalDate from, LocalDate through) {
		static Filters of(String keyword, String fromDate, String throughDate, LocalDate today) {
			String cleaned = keyword == null ? null : keyword.strip();
			if (cleaned != null && cleaned.isEmpty()) cleaned = null;
			if (cleaned != null && cleaned.codePointCount(0, cleaned.length()) > KEYWORD_LIMIT) {
				throw new IllegalArgumentException("商品关键词过长");
			}
			LocalDate from = date(fromDate, today);
			LocalDate through = date(throughDate, today);
			if (from != null && through != null && through.isBefore(from)) {
				throw new IllegalArgumentException("日期范围无效");
			}
			return new Filters(cleaned, from, through);
		}

		private static LocalDate date(String value, LocalDate today) {
			if (!StringUtils.hasText(value)) return null;
			LocalDate date;
			try {
				date = LocalDate.parse(value.strip());
			} catch (DateTimeParseException error) {
				throw new IllegalArgumentException("日期格式无效");
			}
			if (date.getYear() < 1000 || date.isAfter(today)) throw new IllegalArgumentException("日期超出范围");
			return date;
		}

		boolean any() {
			return keyword != null || from != null || through != null;
		}

		String describe(String dateLabel) {
			StringBuilder text = new StringBuilder();
			if (keyword != null) text.append("关键词「").append(keyword).append("」");
			if (from != null || through != null) {
				if (text.length() > 0) text.append("，");
				text.append(dateLabel).append(' ');
				if (from != null && through != null) text.append(from).append(" 至 ").append(through);
				else if (from != null) text.append(from).append(" 及以后");
				else text.append(through).append(" 及以前");
			}
			return text.toString();
		}
	}
}