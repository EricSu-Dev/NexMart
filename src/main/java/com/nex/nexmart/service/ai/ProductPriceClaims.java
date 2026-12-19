package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.nex.nexmart.service.ai.ProductPriceGuidance.Catalog;
import com.nex.nexmart.service.ai.ProductPriceGuidance.Context;
import com.nex.nexmart.service.ai.ProductPriceGuidance.Feature;
import com.nex.nexmart.service.ai.ProductPriceGuidance.Guidance;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** 拒绝来源、数值和常见越界断言；不要求模型逐字使用固定句子。 */
final class ProductPriceClaims {
	private static final int TEXT_LIMIT = 160;
	private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
	private static final Pattern LINK = Pattern.compile("(?i)https?|ftp:|www\\.|javascript:|data:"
			+ "|[a-z0-9-]+\\.[a-z]{2,}(?![a-z])|[<>\\[\\]@]");
	private static final Pattern OUTSIDE_PRICE = Pattern.compile("全网|全球最|站外|外部|其他平台|其他店|别家|电商平台|官方价|官网价|官方售价"
			+ "|市场价|市场售价|市场偏|市场均价|市面|市价|行情|同价位|同档位|同类价格|竞品|历史价|历史最低"
			+ "|最低价|最低售价|市场最低|折扣|券后|到手价|到手仅|补贴|省下|立省|性价比排名|性价比最高|性价比第一|最具性价比|排名"
			+ "|首付|分期价|月供|均价|原厂价|最便宜|最划算|市场(?:上|普遍|更)|比[^。；]{0,20}(?:便宜|更贵)");
	private static final String AMOUNT = "((?:\\d{1,3}(?:,\\d{3})+|\\d{1,15})(?:\\.\\d{1,2})?)";
	private static final Pattern MONEY = Pattern.compile("(?i)(?<![\\d.+\\-−])(?<!\\d,)"
			+ "(?:(?:人民币\\h*¥?|¥|\\b(?:CNY|RMB)\\b)\\h*" + AMOUNT + "\\h*(?:元)?|"
			+ AMOUNT + "\\h*(?:元|块钱?))(?![\\dA-Z]|[.,]\\d)");
	private static final Pattern UNPARSED_MONEY = Pattern.compile("(?i)\\p{Sc}|人民币|\\b(?:USD|HKD|JPY|EUR|CNY|RMB)\\b"
			+ "|港币|港元|美元|欧元|日元|台币|[零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟]"
			+ "[零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟点多余几\\h]*(?:元|块|折|千|万)");
	private static final Pattern PRICE_ROLE = Pattern.compile(
			"(原价|标价|当前(?:公开)?(?:售价|价格|价)?|活动价|实际售价|本站售价|现价)\\h*(?:为|是|:|约)?\\h*$");
	private static final Pattern MODEL = Pattern.compile("(?i)(?<![a-z0-9])(?:iphone\\h*\\d{1,2}(?:\\h*(?:pro|max|plus|air))*"
			+ "|(?:find\\h*)?[a-z]+\\d+[a-z0-9]*(?:\\h*(?:pro|max|plus|ultra))*)(?![a-z0-9])");
	private static final Pattern DIGIT = Pattern.compile("\\p{Nd}");
	private static final Pattern UNVERIFIED_FEATURE = Pattern.compile("芯片|处理器|骁龙|麒麟|天玑|续航|耗电|电池|快充|"
			+ "无线充电|刷新率|高刷|防水|防尘|防摔|影像|画质|长焦|变焦|防抖|相机|摄像|亮度|"
			+ "保修|质保|重量|轻薄|机身厚度|真丝|皮革|羊绒|纯羊毛|纯亚麻|有机棉|抗菌|透气性|现货|包邮|"
			+ "不褪色|低延迟|跑分|不卡顿|能用一整天");
	private static final Pattern CHECK = Pattern.compile("(?:核对|查阅|查看|查证|确认|咨询|问清|了解|试用|实际测量|检查)");
	private static final Pattern ASSERTION = Pattern.compile("凭借|搭载|配备|自带|采用|支持|标称|保证|实际可达|"
			+ "提升了|远超|表现出色|表现稳定|足够强|非常强|很出色|很好|更强");
	private static final Pattern SPEC_TOKEN = Pattern.compile("(?i)USB[- ]?[A-C]|TYPE[- ]?C|Lightning|Micro[- ]?USB"
			+ "|三折叠|双折叠|折叠屏|折叠形态|折叠后|展开后|纯棉|全棉|羊毛|亚麻|涤纶|聚酯纤维");
	private static final Pattern NEGATION = Pattern.compile("(?:不是|并非|不含|没有|不支持|未配备)\\h*$");
	private static final Pattern WRONG_ROLE = Pattern.compile("(?i)(?:\\d\\h*(?:GB|TB)\\h*(?:内存|运存|RAM)"
			+ "|(?:内存|运存|RAM)\\h*(?:为|是|:)?\\h*\\d|\\d\\h*(?:英寸|寸)\\h*(?:机身厚度|机身重量))");

	private ProductPriceClaims() {}

	static Guidance validate(JsonNode reply, Catalog catalog, BigDecimal original, BigDecimal current, List<Context> context) {
		if (reply == null || reply.size() != 3 || !reply.path("analysis").isTextual() || !reply.path("advice").isTextual()
				|| !reply.path("referenceIds").isArray()) return null;
		String analysis = reply.path("analysis").asText().strip();
		String advice = reply.path("advice").asText().strip();
		if (!safeText(analysis) || !safeText(advice) || simplified(analysis).equals(simplified(advice))) return null;

		String wording = ProductPriceEvidence.normalize(analysis + "\n" + advice);
		Set<Integer> cited = new HashSet<>();
		for (JsonNode id : reply.path("referenceIds")) {
			if (!id.isIntegralNumber() || !id.canConvertToInt() || id.intValue() < 1 || id.intValue() > context.size()
					|| !cited.add(id.intValue())) return null;
		}
		var used = new EnumMap<Feature, String>(Feature.class);
		used.putAll(catalog.facts());
		for (int i = 0; i < context.size(); i++) {
			var facts = context.get(i).facts();
			boolean mentioned = mentionsFact(wording, facts);
			if (mentioned != cited.contains(i + 1)) return null;
			if (mentioned) used.putAll(facts);
		}
		if (!mentionsFact(wording, used) || !validClaims(analysis, used, catalog, original, current)
				|| !validClaims(advice, used, catalog, original, current)) return null;
		return new Guidance(analysis, advice, IntStream.range(0, context.size()).filter(i -> cited.contains(i + 1))
				.mapToObj(i -> context.get(i).reference()).toList());
	}

	private static boolean safeText(String text) {
		String normalized = ProductPriceEvidence.normalize(text);
		return text.length() <= TEXT_LIMIT && HAN.matcher(text).find() && ProductPriceGuidance.trustedText(normalized)
				&& !LINK.matcher(normalized).find() && !OUTSIDE_PRICE.matcher(normalized).find();
	}

	private static boolean validClaims(String raw, Map<Feature, String> facts, Catalog catalog,
	                                   BigDecimal original, BigDecimal current) {
		String text = ProductPriceEvidence.normalize(raw);
		if (WRONG_ROLE.matcher(text).find() || !allowChecksOnly(text)
				|| !ProductPriceContext.mentionsOnlySelectedVariants(text, catalog)) return false;
		var amounts = MONEY.matcher(text);
		var remaining = new StringBuilder();
		while (amounts.find()) {
			var amount = new BigDecimal((amounts.group(1) == null ? amounts.group(2) : amounts.group(1)).replace(",", ""));
			var label = PRICE_ROLE.matcher(text.substring(0, amounts.start()));
			boolean allowed = label.find()
					? amount.compareTo("原价".equals(label.group(1)) || "标价".equals(label.group(1)) ? original : current) == 0
					: amount.compareTo(current) == 0 || amount.compareTo(original) == 0;
			if (!allowed) return false;
			amounts.appendReplacement(remaining, " ");
		}
		amounts.appendTail(remaining);
		String unmatched = remaining.toString();
		for (var entry : facts.entrySet()) {
			var fact = factPattern(entry.getKey(), entry.getValue()).matcher(unmatched);
			while (fact.find()) if (NEGATION.matcher(unmatched.substring(0, fact.start())).find()) return false;
			unmatched = fact.replaceAll(" ");
		}
		var models = MODEL.matcher(catalog.name());
		while (models.find()) unmatched = token(Pattern.quote(models.group())).matcher(unmatched).replaceAll(" ");
		if (facts.containsKey(Feature.FOLD)) {
			unmatched = unmatched.replaceAll("折叠屏|折叠形态|折叠后|展开后", " ");
		}
		return !DIGIT.matcher(unmatched).find() && !UNPARSED_MONEY.matcher(unmatched).find()
				&& !SPEC_TOKEN.matcher(unmatched).find();
	}

	private static boolean allowChecksOnly(String text) {
		for (String clause : text.split("[。;!?，,\\r\\n]")) {
			var feature = UNVERIFIED_FEATURE.matcher(clause);
			if (!feature.find()) continue;
			String before = clause.substring(0, feature.start());
			String after = clause.substring(feature.start());
			if (!CHECK.matcher(before).find() || ASSERTION.matcher(before).find()) return false;
			if (ASSERTION.matcher(after).find() && !before.matches(".*(?:是否|有无|能否)\\h*$")) return false;
		}
		return true;
	}

	private static boolean mentionsFact(String text, Map<Feature, String> facts) {
		return facts.entrySet().stream().anyMatch(entry -> factPattern(entry.getKey(), entry.getValue()).matcher(text).find());
	}

	private static Pattern factPattern(Feature feature, String value) {
		String expression = switch (feature) {
			case STORAGE -> Pattern.quote(value.substring(0, value.length() - 2)) + "\\h*" + value.substring(value.length() - 2);
			case SCREEN -> Pattern.quote(value.replaceFirst("英?寸$", "")) + "\\h*(?:英寸|寸)";
			case PORT -> switch (value) {
				case "USB-C", "USBC", "TYPE-C", "TYPEC" -> "(?:USB|TYPE)[-\\h]?C";
				case "MICRO-USB", "MICROUSB" -> "MICRO[-\\h]?USB";
				default -> Pattern.quote(value);
			};
			case MATERIAL -> material(value);
			case FOLD -> Pattern.quote(value);
		};
		return token(expression);
	}

	private static String material(String value) {
		boolean full = value.startsWith("100%");
		String name = full ? value.substring(4) : value;
		if (name.equals("纯棉") || name.equals("全棉")) name = "(?:纯棉|全棉)";
		else if (name.equals("棉") && !full) name = "(?<![纯全])棉";
		else name = Pattern.quote(name);
		return full ? "(?:100\\h*%\\h*)?" + name : name;
	}

	private static Pattern token(String expression) {
		return Pattern.compile("(?i)(?<![a-z0-9.])(?:" + expression + ")(?![a-z0-9])");
	}

	private static String simplified(String text) {
		return ProductPriceEvidence.normalize(text).replaceAll("[\\p{P}\\s]", "");
	}
}
