package com.nex.nexmart.service.ai;

import com.nex.nexmart.service.ai.AiProductSearchService.Filters;
import com.nex.nexmart.service.ai.ProductSearchAliasConfig.Entry;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 基于配置的纯文本别名归一化。按最长别名匹配，仅处理当前问题中明确出现的别名，
 * 配件、比较、排除语境不改写；已有规范词的结果不重复改写，型号信息保留。
 */
final class ProductSearchAliasResolver {
	private static final Pattern MODEL_TOKEN = Pattern.compile(
			"(?i)(?<![a-z0-9])(?:air|pro|mini|plus|max|m\\d{1,2}|\\d{1,2}(?:\\.\\d+)?(?:英寸|寸)|\\d{1,3}(?:\\s?(?:gb|g|tb))|\\d{4}款)(?![a-z0-9])");
	private static final String ACCESSORY_WORDS = "(?:保护套|保护壳|保护膜|钢化膜|贴膜|支架|键盘|充电器|数据线|耳机|手写笔|触控笔|鼠标|收纳包|内胆包)";
	private static final Pattern ACCESSORY_TAIL = Pattern.compile(
			"^(?:电脑)?(?:的|专用|用的|配套的|配套|用)?(?:保护|壳套|壳|套|钢化|膜|贴膜|支架|键盘|充电|数据线|耳机|手写|触控|笔|鼠标|收纳|内胆|包(?!邮))");
	private static final Pattern ACCESSORY_NEAR = Pattern.compile("^.{0,10}?" + ACCESSORY_WORDS);
	private static final Pattern COMPARISON_AFTER = Pattern.compile(
			"(?:电脑)?(?:和|与|跟|还是|对比|比较|pk|vs)", Pattern.CASE_INSENSITIVE);
	private static final Pattern COMPARISON_BEFORE = Pattern.compile(
			"(?:对比|比较|和|与|跟).{0,12}$");
	private static final Pattern EXCLUSION_BEFORE = Pattern.compile(
			"(?:不要|不想要|不想买|不考虑|排除|除了|去掉|别买|不选).{0,6}$");
	private static final Pattern EXCLUSION_AFTER = Pattern.compile("^(?:电脑)?(?:除外|不要|不考虑|算了)");

	private ProductSearchAliasResolver() {}

	static Filters normalize(String question, Filters filters, Map<Long, String> categories,
	                         ProductSearchAliasConfig config) {
		if (question == null || question.isBlank() || filters == null || config == null || config.entries().isEmpty()) {
			return filters;
		}
		String compact = compact(question);
		String matchedAlias = null;
		Entry matchedEntry = null;
		Set<String> matchedCanonicals = new HashSet<>();
		for (Entry entry : config.entries()) {
			for (String alias : entry.aliases()) {
				String compactAlias = compact(alias);
				if (compactAlias.isEmpty() || !compact.contains(compactAlias)) continue;
				matchedCanonicals.add(entry.canonical().toLowerCase(Locale.ROOT));
				if (matchedAlias == null || compactAlias.length() > matchedAlias.length()) {
					matchedAlias = compactAlias;
					matchedEntry = entry;
				}
			}
		}
		if (matchedEntry == null || matchedCanonicals.size() > 1) return filters;
		for (String alias : matchedEntry.aliases()) {
			String compactAlias = compact(alias);
			if (compactAlias.isEmpty() || !compact.contains(compactAlias)) continue;
			if (inGuardedContext(compact, compactAlias)) return filters;
		}

		String canonical = matchedEntry.canonical();
		Long resolved = config.categoryIdOf(matchedEntry, categories);
		Long categoryId = resolved != null ? resolved : filters.categoryId();
		String keyword = filters.keyword();
		if (keyword != null && keyword.toLowerCase(Locale.ROOT).contains(canonical.toLowerCase(Locale.ROOT))) {
			return withFilters(keyword, categoryId, filters);
		}
		LinkedHashSet<String> models = new LinkedHashSet<>();
		collectModels(question, models);
		collectModels(keyword, models);
		String normalized = models.isEmpty() ? canonical : canonical + " " + String.join(" ", models);
		return withFilters(normalized, categoryId, filters);
	}

	private static boolean inGuardedContext(String compact, String alias) {
		int from = 0;
		while (true) {
			int index = compact.indexOf(alias, from);
			if (index < 0) return false;
			String tail = compact.substring(index + alias.length());
			if (ACCESSORY_TAIL.matcher(tail).find() || ACCESSORY_NEAR.matcher(tail).find()) return true;
			if (COMPARISON_AFTER.matcher(tail).lookingAt()) return true;
			if (EXCLUSION_AFTER.matcher(tail).lookingAt()) return true;
			String head = compact.substring(0, index);
			if (COMPARISON_BEFORE.matcher(head).find() || EXCLUSION_BEFORE.matcher(head).find()) return true;
			from = index + alias.length();
		}
	}

	private static void collectModels(String text, Set<String> models) {
		if (text == null || text.isBlank()) return;
		Matcher matcher = MODEL_TOKEN.matcher(text);
		while (matcher.find()) models.add(canonicalModel(matcher.group()));
	}

	private static String canonicalModel(String token) {
		String compact = token.replaceAll("\\s+", "");
		String lower = compact.toLowerCase(Locale.ROOT);
		return switch (lower) {
			case "air" -> "Air";
			case "pro" -> "Pro";
			case "mini" -> "mini";
			case "plus" -> "Plus";
			case "max" -> "Max";
			default -> compact.toUpperCase(Locale.ROOT);
		};
	}

	private static String compact(String text) {
		return text.replaceAll("\\s|\\p{Z}", "");
	}

	private static Filters withFilters(String keyword, Long categoryId, Filters source) {
		return new Filters(keyword, categoryId, source.minPrice(), source.maxPrice(),
				source.inStock(), source.sortBy(), source.sortOrder());
	}
}