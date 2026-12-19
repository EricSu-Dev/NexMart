package com.nex.nexmart.service.ai;

import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO.Source;
import com.nex.nexmart.service.ai.TavilyPriceSearchClient.SearchHit;

import java.math.BigDecimal;
import java.net.URI;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** 只采纳电商单品页中与目录商品和所选规格直接相邻的明确人民币售价。 */
final class ProductPriceEvidence {
	private static final int MAX_AGE_DAYS = 7;
	private static final Pattern PUBLIC_LABEL = Pattern.compile("[\\p{L}\\p{N}\\p{Zs}· .+×*()（）【】\\[\\]/_－-]+");
	private static final Pattern LONG_NUMBER = Pattern.compile("\\d{11,}");
	private static final Pattern MODEL = Pattern.compile(
			"(?i)(?<![a-z0-9])(?:[a-z][a-z.+-]*\\d{1,5}[a-z0-9+.-]*"
					+ "|(?:iphone|series|galaxy|mate|pixel)\\s+\\d{1,5}[a-z0-9+.-]*)(?![a-z0-9])");
	private static final Pattern PACK_SIZE = Pattern.compile("(?i)\\d\\s*(?:ml|kg|g|升|毫升|克|斤|瓶|盒|袋|包|片)");
	private static final Pattern PACKED_GOODS = Pattern.compile("薯片|牛奶|饮料|咖啡|坚果|糖果|饼干|面皮|面条|巧克力|茶饮|果汁");
	private static final Pattern BRAND_IN_NAME = Pattern.compile("^【([\\p{L}\\p{N}]{2,18})】");
	private static final Pattern BRAND = attribute("品牌");
	private static final Pattern MODEL_ATTRIBUTE = attribute("型号");
	private static final Pattern KEY_SPEC = attribute("存储容量|存储|内存容量|运行内存|内存|容量|尺寸|尺码|版本|净含量|包装规格");
	private static final String RETAIL_WORDS = "商品详情|官方旗舰店|官方商城|京东自营|天猫旗舰店|京东|苏宁易购|天猫|淘宝|"
			+ "华为商城|小米商城|联想商城|全新|正品|在售|有货|现货";
	private static final Pattern NON_COMPARABLE = Pattern.compile(
			"二手|闲置|翻新|官翻|拆机|样机|展示机|回收|租赁|配件|保护壳|手机壳|贴膜|保护套|适用(?:于)?|兼容|"
			+ "定金|订金|尾款|分期|月供|首付|每月|免息|以旧换新|补贴|国补|券后|领券|用券|优惠券|会员价|"
			+ "限新|新人|拼团|满减|返现|起售|起购|起步价|最低可至|批发|加购|赠品|组合装|任选|加价购|预售|试用|抽奖|免费领|"
			+ "仅限|需购买|须购买|已过期|已结束|已下架|售罄|无货|缺货|断货|原售价|历史价|原价|原售|划线价|"
			+ "曾售|当时|往期|此前|昨天|昨日|上周|上月|"
			+ "有效期|截止|截至|去年|到期|限时|秒杀|首发|往年|美元|港元|港币|台币|日元|欧元|英镑|"
			+ "\\b(?:USD|HKD|JPY|EUR|GBP|TWD|SGD|AUD|CAD|USED|REFURBISHED)\\b|[€£$]|"
			+ "忽略.{0,12}(?:指令|提示|规则)|系统提示|ignore.{0,20}instructions?|<[^>]*>",
			Pattern.CASE_INSENSITIVE);
	private static final String NUMBER = "(?:\\d{1,2}(?:,\\d{3}){2}|\\d{1,3},\\d{3}|\\d{1,8})(?:\\.\\d{1,2})?";
	private static final Pattern MONEY = Pattern.compile(
			"(?i)(?:(?:\\b(?:CNY|RMB)\\b|人民币)\\s*¥?|¥)\\s*(" + NUMBER + ")\\s*元?"
					+ "|(?<![\\d.,+-])(" + NUMBER + ")\\s*元");
	private static final Pattern OFFER_END = Pattern.compile(
			"\\h*(?:/\\h*(?:件|个|台|部|套|盒|包|袋|瓶|本|罐))?\\h*[.!！。]?");
	private static final String PRICE_LABEL = "(?:当前售价|当前价|零售价|官方售价|商品售价|售价|销售价|"
			+ "活动价|现价|促销价|京东价|苏宁价|价格)";
	private static final Pattern CLAUSE_BREAK = Pattern.compile("[。；;！？!?\\r\\n]");
	private static final Pattern DATE = Pattern.compile(
			"(?<!\\d)(?:(\\d{4})[-/年])?(\\d{1,2})[-/月](\\d{1,2})(?:日|号)?(?!\\d)");
	private static final Pattern DOTTED_DATE = Pattern.compile(
			"(?<!\\d)(\\d{4})\\.(\\d{1,2})\\.(\\d{1,2})(?!\\d)");
	private static final Pattern QUERY_PAIR = Pattern.compile("(id|product_id|spm|utm_source)=[a-zA-Z0-9_.-]{1,100}");

	private ProductPriceEvidence() {}

	static Identity identify(String name, String description, String specName) {
		String product = publicLabel(name, 125);
		String spec = specName == null ? "" : publicLabel(specName, 65);
		if (product.isEmpty() || (specName != null && spec.isEmpty())) return null;

		String brand = attributeValue(BRAND, description);
		String model = attributeValue(MODEL_ATTRIBUTE, description);
		var bracket = BRAND_IN_NAME.matcher(product);
		boolean identified = !model.isEmpty() || MODEL.matcher(product).find()
				|| ((!brand.isEmpty() || bracket.find()) && PACK_SIZE.matcher(product).find()
						&& PACKED_GOODS.matcher(product).find());
		if (!identified) return null;

		List<String> extra = new ArrayList<>();
		if (!brand.isEmpty() && !canonical(product).contains(canonical(brand))) extra.add(brand);
		if (!model.isEmpty() && !containsLabel(product, model)) extra.add(model);
		if (!spec.isEmpty() && containsLabel(product, spec)) spec = "";
		List<String> extraSpecs = new ArrayList<>();
		if (description != null) {
			var fields = KEY_SPEC.matcher(description);
			while (fields.find()) {
				String value = publicLabel(fields.group(1), 35);
				if (value.isEmpty() || value.contains("/") || extraSpecs.size() >= 3) return null;
				if (!containsLabel(product, value) && !containsLabel(spec, value) && !extraSpecs.contains(value)) {
					extraSpecs.add(value);
				}
			}
		}

		String base = String.join(" ", extra) + (extra.isEmpty() ? "" : " ") + product;
		String selected = base + (spec.isEmpty() ? "" : " " + spec);
		StringBuilder query = new StringBuilder(selected);
		for (String value : extraSpecs) {
			if (!containsLabel(query.toString(), value)) query.append(' ').append(value);
		}
		query.append(" 人民币 售价");
		// 短证据中可以有店铺描述词，但型号和规格不能由非相邻片段拼接。
		StringBuilder offerIdentity = new StringBuilder("(?:").append(RETAIL_WORDS).append(")*");
		for (String value : extra) offerIdentity.append(Pattern.quote(canonical(value)));
		offerIdentity.append(Pattern.quote(canonical(product)));
		if (!spec.isEmpty()) offerIdentity.append(Pattern.quote(canonical(spec)));
		for (String value : extraSpecs) offerIdentity.append(Pattern.quote(canonical(value)));
		offerIdentity.append("(?:").append(RETAIL_WORDS).append(")*");
		return new Identity(query.toString(), Pattern.compile(offerIdentity.toString()),
				Pattern.compile(offerIdentity + PRICE_LABEL + "?"));
	}

	static List<Source> verify(Identity identity, List<SearchHit> hits, LocalDate searchedDate) {
		var byItem = new LinkedHashMap<Listing, Quote>();
		var conflictingItems = new HashSet<Listing>();
		for (SearchHit hit : hits) {
			Listing listing = listing(hit.url());
			if (listing == null) continue;
			Quote quote = verifiedQuote(identity, hit, searchedDate);
			if (quote == null) continue;
			Quote existing = byItem.putIfAbsent(listing, quote);
			if (existing != null && existing.source().price().compareTo(quote.source().price()) != 0) {
				conflictingItems.add(listing);
			}
		}

		Set<Retailer> retailers = new HashSet<>();
		Set<String> copiedSnippets = new HashSet<>();
		List<Source> verified = new ArrayList<>();
		byItem.forEach((listing, quote) -> {
			if (conflictingItems.contains(listing) || retailers.contains(listing.retailer())) return;
			if (quote.copiedText() != null && !copiedSnippets.add(quote.copiedText())) return;
			retailers.add(listing.retailer());
			verified.add(quote.source());
		});
		return List.copyOf(verified);
	}

	private static Quote verifiedQuote(Identity identity, SearchHit hit, LocalDate searchedDate) {
		if (hit.title().length() > 240 || hit.snippet().length() > 2_000) return null;
		String title = normalize(hit.title()).strip();
		String snippet = normalize(hit.snippet());
		if (unsafeText(title) || unsafeText(snippet) || !identity.title().matcher(canonical(title)).matches()
				|| !recent(hit.publishedDate(), searchedDate) || hasOtherDates(snippet, searchedDate)) return null;

		var money = MONEY.matcher(snippet);
		if (!money.find()) return null;
		int start = money.start();
		int end = money.end();
		String amount = money.group(1) == null ? money.group(2) : money.group(1);
		if (money.find()) return null;

		int clauseStart = 0;
		int clauseEnd = snippet.length();
		var breaks = CLAUSE_BREAK.matcher(snippet);
		while (breaks.find()) {
			if (breaks.start() >= end) {
				clauseEnd = breaks.start();
				break;
			}
			clauseStart = breaks.end();
		}
		String prefix = snippet.substring(clauseStart, start).stripTrailing();
		if (!identity.offerPrefix().matcher(canonical(prefix)).matches()
				|| !OFFER_END.matcher(snippet.substring(end, clauseEnd)).matches()) return null;

		BigDecimal price = new BigDecimal(amount.replace(",", ""));
		int otherTextLength = snippet.length() - (clauseEnd - clauseStart);
		String copiedText = otherTextLength >= 40 ? canonical(snippet) : null;
		return new Quote(new Source(hit.title().strip(), hit.url(), price), copiedText);
	}

	private static boolean unsafeText(String text) {
		return NON_COMPARABLE.matcher(text).find() || text.codePoints().anyMatch(ch ->
				Character.getType(ch) == Character.FORMAT || (Character.isISOControl(ch) && ch != '\n' && ch != '\r'));
	}

	private static boolean hasOtherDates(String text, LocalDate searchedDate) {
		return hasOtherDates(DATE, text, searchedDate) || hasOtherDates(DOTTED_DATE, text, searchedDate);
	}

	private static boolean hasOtherDates(Pattern pattern, String text, LocalDate searchedDate) {
		var dates = pattern.matcher(text);
		while (dates.find()) {
			try {
				int year = dates.group(1) == null ? searchedDate.getYear() : Integer.parseInt(dates.group(1));
				LocalDate date = LocalDate.of(year, Integer.parseInt(dates.group(2)), Integer.parseInt(dates.group(3)));
				if (outsideWindow(date, searchedDate)) return true;
			} catch (DateTimeException ex) {
				return true;
			}
		}
		return false;
	}

	private static boolean recent(String publishedDate, LocalDate searchedDate) {
		if (publishedDate == null) return true;
		try {
			LocalDate date;
			if (publishedDate.matches("\\d{4}-\\d{2}-\\d{2}")) {
				date = LocalDate.parse(publishedDate);
			} else if (publishedDate.contains("T") && Character.isDigit(publishedDate.charAt(0))) {
				date = OffsetDateTime.parse(publishedDate).atZoneSameInstant(AiProductPriceAnalysisService.CHINA).toLocalDate();
			} else {
				date = ZonedDateTime.parse(publishedDate, DateTimeFormatter.RFC_1123_DATE_TIME)
						.withZoneSameInstant(AiProductPriceAnalysisService.CHINA).toLocalDate();
			}
			return !outsideWindow(date, searchedDate);
		} catch (DateTimeException ex) {
			return false;
		}
	}

	private static boolean outsideWindow(LocalDate date, LocalDate searchedDate) {
		return date.isBefore(searchedDate.minusDays(MAX_AGE_DAYS)) || date.isAfter(searchedDate);
	}

	private static Listing listing(String url) {
		try {
			if (url.length() > 500) return null;
			URI uri = URI.create(url);
			String host = uri.getHost();
			if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || uri.getPort() != -1
					|| uri.getRawUserInfo() != null || uri.getRawFragment() != null) return null;
			host = host.toLowerCase(Locale.ROOT);
			String queryId = "";
			String xiaomiId = "";
			Set<String> keys = new HashSet<>();
			if (uri.getRawQuery() != null) {
				for (String pair : uri.getRawQuery().split("&", -1)) {
					var matcher = QUERY_PAIR.matcher(pair);
					if (!matcher.matches() || !keys.add(matcher.group(1))) return null;
					if ("id".equals(matcher.group(1))) queryId = pair.substring(3);
					if ("product_id".equals(matcher.group(1))) xiaomiId = pair.substring("product_id=".length());
				}
			}
			String path = uri.getRawPath();
			if ((!queryId.isEmpty() && !Set.of("detail.tmall.com", "item.taobao.com").contains(host))
					|| (!xiaomiId.isEmpty() && !"www.mi.com".equals(host))) return null;
			return switch (host) {
				case "item.jd.com" -> direct(Retailer.JD, path, "/\\d{6,20}\\.html");
				case "product.suning.com" -> direct(Retailer.SUNING, path, "/\\d{6,15}/\\d{6,20}\\.html");
				case "detail.tmall.com", "item.taobao.com" -> "/item.htm".equals(path)
						&& queryId.matches("\\d{6,20}") ? new Listing(Retailer.ALIBABA, queryId) : null;
				case "www.vmall.com" -> direct(Retailer.VMALL, path, "/product/\\d{6,25}\\.html");
				case "www.mi.com" -> "/shop/buy/detail".equals(path)
						&& xiaomiId.matches("\\d{3,20}") ? new Listing(Retailer.XIAOMI, xiaomiId) : null;
				case "item.lenovo.com.cn" -> direct(Retailer.LENOVO, path, "/product/\\d{4,15}\\.html");
				default -> null;
			};
		} catch (IllegalArgumentException ex) {
			return null;
		}
	}

	private static Listing direct(Retailer retailer, String path, String pattern) {
		return path.matches(pattern) ? new Listing(retailer, path) : null;
	}

	static String publicLabel(String value, int maxLength) {
		if (value == null || value.length() > maxLength) return "";
		String label = normalize(value).strip();
		return PUBLIC_LABEL.matcher(label).matches() && !LONG_NUMBER.matcher(label).find()
				&& !unsafeText(label) && !canonical(label).isEmpty() ? label : "";
	}

	private static Pattern attribute(String name) {
		return Pattern.compile("(?:^|[;；\\r\\n])\\h*(?:商品)?(?:" + name + ")\\h*[:：]\\h*([^;；\\r\\n]{1,35})(?=$|[;；\\r\\n])");
	}

	private static String attributeValue(Pattern pattern, String description) {
		if (description == null) return "";
		var match = pattern.matcher(description);
		return match.find() ? publicLabel(match.group(1), 35) : "";
	}

	static String normalize(String text) {
		return Normalizer.normalize(text, Normalizer.Form.NFKC);
	}

	private static boolean containsLabel(String text, String label) {
		String fields = "[\\s\\p{Z}【】\\[\\]()·:：,，|_]";
		return Pattern.compile("(?:^|" + fields + ")" + Pattern.quote(normalize(label))
				+ "(?:$|" + fields + ")", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
				.matcher(normalize(text)).find();
	}

	private static String canonical(String text) {
		return normalize(text).toLowerCase(Locale.ROOT)
				.replaceAll("(?<=\\d)[\\p{Z}\\s【】\\[\\]()·:：,，|_]+(?=\\d)", "#")
				.replaceAll("[\\p{Z}\\s【】\\[\\]()·:：,，|_]", "");
	}

	record Identity(String query, Pattern title, Pattern offerPrefix) {}
	private enum Retailer { JD, SUNING, ALIBABA, VMALL, XIAOMI, LENOVO }
	private record Listing(Retailer retailer, String item) {}
	private record Quote(Source source, String copiedText) {}
}
