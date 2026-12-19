package com.nex.nexmart.service.ai;

import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO.Reference;
import com.nex.nexmart.service.ai.ProductPriceGuidance.Catalog;
import com.nex.nexmart.service.ai.ProductPriceGuidance.Context;
import com.nex.nexmart.service.ai.ProductPriceGuidance.Feature;
import com.nex.nexmart.service.ai.TavilyPriceSearchClient.SearchHit;

import java.net.URI;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 只使用同一批搜索结果中的官方型号规格页，不访问返回的 URL。 */
final class ProductPriceContext {
	private static final Pattern MODEL = Pattern.compile("(?i)(?<![a-z0-9])(?:find\\h*x\\d+[a-z0-9]*"
			+ "(?:\\h*(?:pro|max|ultra|plus))*|mate\\h*xt[a-z0-9]*|iphone\\h*\\d+"
			+ "(?:\\h*(?:pro|max|plus|air))*)(?![a-z0-9])");
	private static final Pattern CAPACITY = Pattern.compile("(?i)(?<!\\d)\\d{1,4}\\h*(?:GB|TB)\\b");
	private static final Pattern VARIANT = Pattern.compile("追光红|霜白|玄黑|皓白|银色|深蓝色|黑色|白色|钛色|国行|港版|"
			+ "海外版|国际版|大陆版|美版|日版|欧版|全网通");
	private static final Pattern VARIANT_FIELD = Pattern.compile(
			"(?:^|[。；;\\r\\n])\\h*(?:颜色|配色|版本)\\h*[:：]\\h*([^。；;\\r\\n]+)");
	private static final Pattern OFFER = Pattern.compile("(?i)二手|闲置|翻新|官翻|拆机|回收|样机|售价|￥|¥|RMB|CNY|"
			+ "\\d\\h*元|券后|预售|折扣|秒杀|首付|以旧换新|比价|\\$|€|USD|HKD");
	private static final Map<String, Pattern> SPEC_PAGES = Map.of(
			"www.oppo.com", Pattern.compile("/cn/smartphones/(?:series-[a-z0-9-]+/)?([a-z0-9-]+)/specs/?"),
			"consumer.huawei.com", Pattern.compile("/cn/phones/([a-z0-9-]+)/specs/?"),
			"www.apple.com", Pattern.compile("/cn/([a-z0-9-]+)/specs/?"));

	private ProductPriceContext() {}

	static boolean mentionsOnlySelectedVariants(String text, Catalog catalog) {
		return tokens(VARIANT, catalog.name() + " " + catalog.spec()).containsAll(tokens(VARIANT, text));
	}

	static List<Context> select(Catalog catalog, List<SearchHit> hits) {
		var models = tokens(MODEL, catalog.name());
		if (models.size() != 1) return List.of();
		String model = models.iterator().next();
		String selected = catalog.name() + " " + catalog.spec();
		var sizes = tokens(CAPACITY, selected);
		if (catalog.facts().containsKey(Feature.STORAGE)) sizes.add(key(catalog.facts().get(Feature.STORAGE)));
		var variants = tokens(VARIANT, selected);
		List<Context> candidates = new ArrayList<>();
		Set<String> urls = new HashSet<>();
		for (SearchHit hit : hits) {
			if (hit.title().length() > 120 || hit.snippet().length() > 2_000) continue;
			if (!isOfficialSpecPage(hit.url(), model) || !isSpecTitle(hit.title(), model)) continue;
			String snippet = ProductPriceEvidence.normalize(hit.snippet());
			if (!ProductPriceGuidance.trustedText(snippet) || OFFER.matcher(snippet).find()
					|| !Set.of(model).containsAll(tokens(MODEL, snippet))
					|| !sizes.containsAll(tokens(CAPACITY, snippet))
					|| !variants.containsAll(tokens(VARIANT, snippet)) || !matchesVariantFields(snippet, selected, variants)) continue;
			var facts = ProductPriceGuidance.fields(snippet);
			// 缺少所选容量证据时，不能从通用规格页推断容量。与本站资料冲突则不采用整条资料。
			if (facts.entrySet().stream().anyMatch(field -> catalog.facts().containsKey(field.getKey())
					&& !catalog.facts().get(field.getKey()).equals(field.getValue()))) continue;
			facts.remove(Feature.STORAGE);
			facts.keySet().removeAll(catalog.facts().keySet());
			if (!facts.isEmpty() && urls.add(hit.url())) {
				candidates.add(new Context(new Reference(hit.title().strip(), hit.url()), facts));
			}
		}
		// 同一参数出现不同值时不给模型；一致的值只保留一个来源。
		var conflicts = candidates.stream().flatMap(context -> context.facts().entrySet().stream())
				.collect(Collectors.groupingBy(Map.Entry::getKey,
						Collectors.mapping(Map.Entry::getValue, Collectors.toSet())));
		var used = EnumSet.noneOf(Feature.class);
		List<Context> verified = new ArrayList<>();
		for (Context candidate : candidates) {
			candidate.facts().entrySet().removeIf(field -> conflicts.get(field.getKey()).size() != 1 || !used.add(field.getKey()));
			if (!candidate.facts().isEmpty()) verified.add(candidate);
			if (verified.size() == 2) break;
		}
		return verified;
	}

	private static boolean isOfficialSpecPage(String link, String model) {
		try {
			URI uri = URI.create(link);
			if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
					|| uri.getPort() != -1 || uri.getRawQuery() != null || uri.getRawFragment() != null) return false;
			var path = SPEC_PAGES.get(uri.getHost().toLowerCase(Locale.ROOT));
			if (path == null) return false;
			var match = path.matcher(uri.getRawPath());
			return match.matches() && model.equals(key(match.group(1)));
		} catch (IllegalArgumentException ex) {
			return false;
		}
	}

	private static boolean isSpecTitle(String title, String model) {
		String normalized = key(title).replace("｜", "|");
		return normalized.matches("(?:oppo|huawei|华为|apple|苹果)?" + Pattern.quote(model)
				+ "(?:非凡大师)?(?:技术规格|规格参数|产品参数|技术参数|规格|参数)"
				+ "(?:\\|?(?:oppo|华为|huawei|apple|苹果)(?:官方网站|官网|中国|中国大陆)?)?");
	}

	private static boolean matchesVariantFields(String snippet, String selected, Set<String> variants) {
		var fields = VARIANT_FIELD.matcher(snippet);
		while (fields.find()) {
			String value = fields.group(1).strip();
			if (variants.contains(key(value))) continue;
			var label = Pattern.compile("(?<![\\p{L}\\p{N}])" + Pattern.quote(value) + "(?![\\p{L}\\p{N}])");
			if (!label.matcher(ProductPriceEvidence.normalize(selected)).find()) return false;
		}
		return true;
	}

	private static Set<String> tokens(Pattern pattern, String text) {
		var tokens = new HashSet<String>();
		var matcher = pattern.matcher(ProductPriceEvidence.normalize(text));
		while (matcher.find()) tokens.add(key(matcher.group()));
		return tokens;
	}

	private static String key(String text) {
		return ProductPriceEvidence.normalize(text).toLowerCase(Locale.ROOT).replaceAll("[\\h-]+", "");
	}
}
