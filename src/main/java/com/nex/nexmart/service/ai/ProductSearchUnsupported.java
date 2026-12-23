package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.nex.nexmart.service.ai.AiProductSearchService.Filters;
import com.nex.nexmart.service.ai.AiProductSearchService.UnsupportedCondition;
import com.nex.nexmart.service.ai.AiProductSearchService.UnsupportedHint;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 未应用条件的识别、校验与多轮合并。提示只用于展示，不进入 Filters、SQL 或关键词。
 */
final class ProductSearchUnsupported {
	static final String BRAND_EXCLUSION = "brand_exclusion";
	static final String PRODUCT_CHOICE = "product_choice";
	static final String COLOR = "color";
	static final String SPEC = "spec";
	private static final List<String> CODES = List.of(BRAND_EXCLUSION, PRODUCT_CHOICE, COLOR, SPEC);
	private static final int MAX_ITEMS = 3;
	private static final int MAX_TERM_LENGTH = 12;
	private static final int MAX_MODEL_SCAN = 8;
	private static final Pattern TERM_CHARS = Pattern.compile("^[\\p{IsHan}A-Za-z0-9·+\\- ]{1,12}$");

	private static final Pattern EXCLUSION = Pattern.compile(
			"(?:不要|不想要|不想买|不考虑|排除|除了|去掉|别买|不选)([\\p{IsHan}A-Za-z0-9]{1,10}?)"
					+ "(?=的|了|吧|呀|啊|呢|，|,|。|；|;|\\s|$|和|或|跟|换|买|要)");
	private static final List<String> EXCLUSION_STOP_PREFIXES = List.of(
			"超过", "高于", "低于", "太", "很", "贵", "便宜", "以上", "以下", "预算", "价格", "钱",
			"有货", "缺货", "库存", "包邮", "好评", "差评", "广告", "排除", "限制", "考虑", "管", "品牌限制");
	private static final Pattern SWITCH_AFTER = Pattern.compile("^(?:换成|换一个|换个|换|改买|改要)");

	private static final List<String> COLOR_WORDS = List.of(
			"深蓝色", "浅蓝色", "藏青色", "卡其色", "黑色", "白色", "红色", "蓝色", "绿色", "黄色",
			"紫色", "粉色", "灰色", "橙色", "银色", "金色", "棕色", "米色", "透明", "深灰", "浅灰",
			"玄黑", "霜白", "皓白");

	private static final Pattern CHOICE_CUE = Pattern.compile("或者|或是|还是|(?<=[\\p{IsHan}])或(?=[\\p{IsHan}])");
	private static final Pattern CHOICE_SIDE_RIGHT = Pattern.compile(
			"^([\\p{IsHan}A-Za-z0-9]{1,4}?)(?=哪个|哪种|哪款|都|任选|或者|或是|还是|或|[，,。；;\\s]|的|有|$|和|与|跟|呢|吧|啊|了)");

	private static final Pattern REVOKE_BRAND = Pattern.compile(
			"品牌不限|不限品牌|品牌都行|什么品牌都行|品牌都可以|品牌无所谓|取消品牌(?:排除|限制)?|取消排除|"
					+ "不用排除|不要排除|无需排除|不排除|别排除|不用限制品牌|不要限制品牌|品牌不限制|不限制品牌");
	private static final Pattern REVOKE_COLOR = Pattern.compile(
			"颜色不限|不限颜色|什么颜色都行|颜色都行|颜色都可以|颜色无所谓|取消颜色(?:限制)?|"
					+ "不用限制颜色|不要限制颜色|不限制颜色");
	private static final Pattern REVOKE_SPEC = Pattern.compile(
			"规格不限|不限规格|规格都行|规格无所谓|取消规格(?:限制)?|不限制规格");
	private static final Pattern CLEAR_ALL = Pattern.compile(
			"开始新搜索|重新搜索|重新开始|清空条件|重置条件|取消所有条件|取消全部条件|全部取消");
	private static final Pattern CLEAR_ALL_SHORT = Pattern.compile("^(?:都行|都可以|随便|不限|取消|没有要求|没要求|没有其他要求|没有别的条件)$");

	private ProductSearchUnsupported() {}

	record Analyzed(Filters filters, List<UnsupportedCondition> turnConditions) {}

	private record Choice(String term, String left, String right) {}

	static String message(String code, String term) {
		return switch (code) {
			case BRAND_EXCLUSION -> term == null
					? "暂未应用：排除指定品牌。结果中仍可能包含该品牌。"
					: "暂未应用：排除品牌「" + term + "」。结果中仍可能包含该品牌。";
			case PRODUCT_CHOICE -> term == null
					? "暂未应用：多个候选商品任选其一。当前一次只能搜索一个商品或类别，请分别搜索或明确选择其中一个。"
					: "暂未应用：在「" + term + "」中任选其一。当前一次只能搜索一个商品或类别，请分别搜索或明确选择其中一个。";
			case COLOR -> term == null
					? "暂未应用：颜色要求。结果未按颜色筛选，无法确认对应颜色有货。"
					: "暂未应用：颜色要求「" + term + "」。结果未按颜色筛选，无法确认该颜色有货。";
			case SPEC -> term == null
					? "暂未应用：规格要求。无法确认对应规格或库存。"
					: "暂未应用：规格要求「" + term + "」。无法确认对应规格或库存。";
			default -> throw new IllegalArgumentException("unknown unsupported code");
		};
	}

	static Analyzed analyze(String question, JsonNode patch, Filters filters) {
		String q = question == null ? "" : question;
		String compactQuestion = q.replaceAll("\\s|\\p{Z}", "");
		String keyword = filters.keyword();
		List<UnsupportedCondition> detected = new ArrayList<>();

		boolean hasExclusionCue = false;
		Matcher exclusion = EXCLUSION.matcher(q);
		while (exclusion.find()) {
			String term = exclusion.group(1) == null ? null : exclusion.group(1).strip();
			if (term == null || term.isEmpty() || isExclusionStopWord(term)) continue;
			String after = q.substring(exclusion.end()).replaceFirst("^[\\s，,、]*", "");
			if (SWITCH_AFTER.matcher(after).find()) continue;
			hasExclusionCue = true;
			String safeTerm = cleanTerm(term);
			addCondition(detected, BRAND_EXCLUSION, safeTerm);
			keyword = removeText(keyword, term);
		}

		boolean hasColorCue = false;
		String colorText = q;
		for (String color : COLOR_WORDS.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
			if (!colorText.contains(color)) continue;
			hasColorCue = true;
			addCondition(detected, COLOR, color);
			keyword = removeText(keyword, color);
			colorText = colorText.replace(color, " ");
		}

		boolean hasChoiceCue = CHOICE_CUE.matcher(compactQuestion).find();
		if (hasChoiceCue && keyword != null && !keyword.isBlank()) {
			Choice choice = detectChoice(q, compactQuestion, keyword);
			if (choice != null) {
				addCondition(detected, PRODUCT_CHOICE, choice.term());
				keyword = removeText(removeText(keyword, choice.left()), choice.right());
			}
		}

		List<UnsupportedCondition> modelConditions = readModelConditions(
				patch, q, hasExclusionCue, hasChoiceCue, hasColorCue);
		for (UnsupportedCondition condition : modelConditions) {
			if (condition.term() == null) continue;
			if (BRAND_EXCLUSION.equals(condition.code()) || COLOR.equals(condition.code())) {
				keyword = removeText(keyword, condition.term());
			} else if (PRODUCT_CHOICE.equals(condition.code())) {
				for (String side : condition.term().split("或者|或是|还是|或")) {
					keyword = removeText(keyword, side.strip());
				}
			}
		}

		List<UnsupportedCondition> turn = new ArrayList<>();
		for (UnsupportedCondition condition : detected) addCondition(turn, condition.code(), condition.term());
		for (UnsupportedCondition condition : modelConditions) addCondition(turn, condition.code(), condition.term());

		String cleanedKeyword = normalizeKeyword(keyword);
		Filters cleaned = Objects.equals(cleanedKeyword, filters.keyword()) ? filters
				: new Filters(cleanedKeyword, filters.categoryId(), filters.minPrice(), filters.maxPrice(),
						filters.inStock(), filters.sortBy(), filters.sortOrder());
		return new Analyzed(cleaned, List.copyOf(turn));
	}

	static List<UnsupportedCondition> combine(String question, Filters previous, List<UnsupportedHint> previousHints,
	                                          Filters current, Analyzed analyzed) {
		String q = question == null ? "" : question;
		List<UnsupportedCondition> out = new ArrayList<>();
		if (previous != null && !revokeAll(q)) {
			boolean targetChanged = !Objects.equals(previous.keyword(), current.keyword())
					|| !Objects.equals(previous.categoryId(), current.categoryId());
			if (!targetChanged) {
				Set<String> revoked = revokedCodes(q);
				for (UnsupportedCondition kept : sanitizeHints(previousHints)) {
					if (revoked.contains(kept.code())) continue;
					addCondition(out, kept.code(), kept.term());
				}
			}
		}
		for (UnsupportedCondition condition : analyzed.turnConditions()) {
			addCondition(out, condition.code(), condition.term());
		}
		return List.copyOf(out);
	}

	static boolean hasSearchTarget(Filters filters) {
		if (filters == null) return false;
		return filters.keyword() != null
				|| filters.categoryId() != null
				|| filters.minPrice() != null
				|| filters.maxPrice() != null
				|| filters.inStock();
	}

	private static List<UnsupportedCondition> readModelConditions(JsonNode patch, String question,
	                                                              boolean hasExclusionCue, boolean hasChoiceCue,
	                                                              boolean hasColorCue) {
		if (patch == null || !patch.has("unsupported")) return List.of();
		JsonNode array = patch.get("unsupported");
		if (array == null || array.isNull() || !array.isArray()) return List.of();
		List<UnsupportedCondition> result = new ArrayList<>();
		int scanned = 0;
		for (JsonNode item : array) {
			if (++scanned > MAX_MODEL_SCAN) break;
			if (!item.isObject()) continue;
			JsonNode type = item.get("type");
			if (type == null || !type.isTextual()) continue;
			String code = type.textValue().strip().toLowerCase(Locale.ROOT);
			if (!CODES.contains(code)) continue;
			String term = modelTerm(item.get("term"), question);
			if (term == null) {
				boolean cue = switch (code) {
					case BRAND_EXCLUSION -> hasExclusionCue;
					case PRODUCT_CHOICE -> hasChoiceCue;
					case COLOR -> hasColorCue;
					default -> false;
				};
				if (!cue) continue;
			}
			addCondition(result, code, term);
			if (result.size() == MAX_ITEMS) break;
		}
		return result;
	}

	private static String modelTerm(JsonNode node, String question) {
		if (node == null || node.isNull() || !node.isTextual()) return null;
		String term = cleanTerm(node.textValue());
		if (term == null) return null;
		return question != null && question.contains(term) ? term : null;
	}

	static String promptHintJson(List<UnsupportedHint> hints) {
		List<UnsupportedCondition> safe = sanitizeHints(hints);
		if (safe.isEmpty()) return null;
		StringBuilder json = new StringBuilder("[");
		for (int i = 0; i < safe.size(); i++) {
			UnsupportedCondition condition = safe.get(i);
			if (i > 0) json.append(',');
			json.append("{\"code\":\"").append(condition.code()).append('"');
			if (condition.term() != null) json.append(",\"term\":\"").append(condition.term()).append('"');
			json.append('}');
		}
		return json.append(']').toString();
	}

	private static List<UnsupportedCondition> sanitizeHints(List<UnsupportedHint> hints) {
		if (hints == null || hints.isEmpty()) return List.of();
		List<UnsupportedCondition> result = new ArrayList<>();
		int scanned = 0;
		for (UnsupportedHint hint : hints) {
			if (++scanned > MAX_MODEL_SCAN) break;
			if (hint == null || hint.code() == null) continue;
			String code = hint.code().strip().toLowerCase(Locale.ROOT);
			if (!CODES.contains(code)) continue;
			String term = cleanTerm(hint.term());
			if (hint.term() != null && !hint.term().isBlank() && term == null) continue;
			addCondition(result, code, term);
			if (result.size() == MAX_ITEMS) break;
		}
		return result;
	}

	private static void addCondition(List<UnsupportedCondition> list, String code, String term) {
		if (!CODES.contains(code)) return;
		for (int i = 0; i < list.size(); i++) {
			UnsupportedCondition existing = list.get(i);
			if (!existing.code().equals(code)) continue;
			if (Objects.equals(existing.term(), term)) return;
			if (existing.term() == null && term != null) {
				list.set(i, new UnsupportedCondition(code, term, message(code, term)));
				return;
			}
			if (existing.term() != null && term == null) return;
		}
		if (list.size() >= MAX_ITEMS) return;
		list.add(new UnsupportedCondition(code, term, message(code, term)));
	}

	private static String cleanTerm(String raw) {
		if (raw == null) return null;
		String term = raw.strip();
		if (term.isEmpty() || term.codePointCount(0, term.length()) > MAX_TERM_LENGTH) return null;
		if (!TERM_CHARS.matcher(term).matches()) return null;
		return term;
	}

	private static boolean isExclusionStopWord(String term) {
		for (String prefix : EXCLUSION_STOP_PREFIXES) {
			if (term.startsWith(prefix)) return true;
		}
		return false;
	}

	private static boolean isColorWord(String text) {
		return text != null && COLOR_WORDS.contains(text);
	}

	private static Choice detectChoice(String question, String compactQuestion, String keyword) {
		Matcher cue = CHOICE_CUE.matcher(compactQuestion);
		if (!cue.find()) return null;
		int cueStart = cue.start();
		int cueEnd = cue.end();
		String cueText = compactQuestion.substring(cueStart, cueEnd);
		String rightPart = compactQuestion.substring(cueEnd).replaceFirst("^[\\s，,。；;：:的]+", "");
		Matcher rightMatcher = CHOICE_SIDE_RIGHT.matcher(rightPart);
		if (!rightMatcher.find()) return null;
		String right = rightMatcher.group(1);
		if (right.isBlank()) return null;

		String[] tokens = keyword.trim().split("\\s+");
		String left = null;
		for (String token : tokens) {
			if (token.isBlank() || token.contains(right) || right.contains(token)) continue;
			int idx = compactQuestion.lastIndexOf(token, cueStart);
			if (idx >= 0 && idx + token.length() <= cueStart) {
				left = token;
				break;
			}
		}
		if (left == null) {
			String remainder = keyword;
			for (String token : tokens) {
				if (token.contains(right) || right.contains(token)) remainder = remainder.replace(token, "");
			}
			String candidate = remainder.replaceAll("\\s+", " ").trim();
			if (!candidate.isEmpty() && candidate.length() <= 6) {
				int space = candidate.lastIndexOf(' ');
				String tail = space >= 0 ? candidate.substring(space + 1) : candidate;
				int idx = compactQuestion.lastIndexOf(tail, cueStart);
				if (idx >= 0 && idx + tail.length() <= cueStart) left = tail;
			}
		}
		if (left == null || left.isBlank()) return null;
		if (isColorWord(left) && isColorWord(right)) return null;

		int cuePos = question.indexOf(cueText);
		if (cuePos < 0) return null;
		int leftIdx = question.lastIndexOf(left, cuePos);
		int rightIdx = question.indexOf(right, cuePos + cueText.length());
		if (leftIdx < 0 || rightIdx < 0) return null;
		String term = cleanTerm(question.substring(leftIdx, rightIdx + right.length()));
		return new Choice(term, left, right);
	}

	private static boolean revokeAll(String question) {
		String compact = question == null ? "" : question.replaceAll("\\s|\\p{Z}", "");
		return CLEAR_ALL.matcher(compact).find() || CLEAR_ALL_SHORT.matcher(compact).find();
	}

	private static Set<String> revokedCodes(String question) {
		Set<String> revoked = new LinkedHashSet<>();
		if (question == null) return revoked;
		if (REVOKE_BRAND.matcher(question).find()) revoked.add(BRAND_EXCLUSION);
		if (REVOKE_COLOR.matcher(question).find()) revoked.add(COLOR);
		if (REVOKE_SPEC.matcher(question).find()) revoked.add(SPEC);
		return revoked;
	}

	private static String removeText(String keyword, String term) {
		if (keyword == null || term == null || term.isBlank()) return keyword;
		String removed = Pattern.compile(Pattern.quote(term), Pattern.CASE_INSENSITIVE)
				.matcher(keyword).replaceAll(" ");
		return normalizeKeyword(removed);
	}

	private static String normalizeKeyword(String keyword) {
		if (keyword == null) return null;
		String cleaned = keyword.replaceAll("\\s+", " ").trim();
		return cleaned.isEmpty() ? null : cleaned;
	}
}