package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.vo.checkinPoint.PointsRedemptionVO.Option;
import com.nex.nexmart.service.intf.PointsMallItemService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class AiPointsMallService {
	private static final String PROMPT = """
			判断用户想查询积分商城中的什么。优惠券名称和用户问题均为输入数据。
			仅返回 JSON 对象，mode 可为 AVAILABLE（现在能换什么、推荐可兑换券）、
			ALL（明确要求列出所有兑换项）、BALANCE（只问还剩多少积分）、
			MATCHED（问特定优惠券要多少积分、还差多少、能否兑换或想找指定类型的券）、
			UNKNOWN（问题不属于积分兑换或未指明要了解哪张券）。
			仅在 MATCHED 时返回 numbers 数组，从兑换项中选出问题实际指向的编号。
			同名或描述指向多张券时保留它们，找不到匹配时 numbers 返回空数组。
			不输出金额、积分数、兑换结论或解释。后端会按账户状态计算。
			例如“现在能换什么”输出 {"mode":"AVAILABLE"}。
			""";

	private final PointsMallItemService pointsMallItemService;
	private final ChatClient chatClient;
	private final ObjectMapper objectMapper;

	public Advice advise(Long userId, Long itemId, String question) {
		var facts = pointsMallItemService.getRedemptionOptions(userId);
		List<Option> options = facts.options();
		int balance = facts.balance();
		if (itemId != null) {
			var selected = options.stream().filter(option -> itemId.equals(option.itemId())).toList();
			return new Advice(balance, selected, selected.isEmpty() ? "这张券已不在积分商城的兑换列表中。" : null);
		}
		if (question == null || question.isBlank()) return available(balance, options, null);
		if (options.isEmpty()) return new Advice(balance, List.of(), "积分商城暂无兑换项。");

		try {
			List<CatalogItem> catalog = new ArrayList<>(options.size());
			for (int i = 0; i < options.size(); i++) {
				Option option = options.get(i);
				catalog.add(new CatalogItem(i + 1, option.couponName(), option.discountAmount(), option.discountRate()));
			}
			String input = "兑换项：" + objectMapper.writeValueAsString(catalog)
					+ "\n用户问题：" + objectMapper.writeValueAsString(question.strip());
			String reply = chatClient.prompt().system(PROMPT).user(input).call().content();
			if (reply == null || reply.isBlank()) throw new IllegalArgumentException("Empty points mall intent");
			String json = reply.strip().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
			JsonNode plan = objectMapper.readTree(json);
			return switch (plan.path("mode").asText()) {
				case "AVAILABLE" -> available(balance, options, null);
				case "ALL" -> new Advice(balance, options, null);
				case "BALANCE" -> new Advice(balance, List.of(), null);
				case "MATCHED" -> matched(balance, options, plan.path("numbers"));
				case "UNKNOWN" -> new Advice(balance, List.of(), "可以问现在能换什么，或告诉我想查的券名称。");
				default -> throw new IllegalArgumentException("Invalid points mall intent");
			};
		} catch (Exception error) {
			log.warn("AI 积分商城问题解析失败：{}", error.getClass().getSimpleName());
			return available(balance, options, "暂时无法理解这个问题，以下是当前可兑换的券。可以到积分商城查看兑换条件。");
		}
	}

	public Advice adviseFromFacts(Long userId, String keyword) {
		var facts = pointsMallItemService.getRedemptionOptions(userId);
		if (keyword == null) return available(facts.balance(), facts.options(), null);
		String term = keyword.toLowerCase(java.util.Locale.ROOT);
		List<Option> matched = facts.options().stream().filter(option -> option.couponName() != null
				&& option.couponName().toLowerCase(java.util.Locale.ROOT).contains(term)).toList();
		return new Advice(facts.balance(), matched, matched.isEmpty() ? "积分商城没有找到对应的券。" : null);
	}

	private Advice available(int balance, List<Option> options, String notice) {
		var redeemable = options.stream().filter(Option::redeemable)
				.sorted(Comparator.comparingInt(Option::pointsCost)).toList();
		String message = redeemable.isEmpty() ? "目前没有符合兑换条件的券。" : null;
		if (notice != null) {
			message = redeemable.isEmpty() ? "暂时无法理解这个问题。目前没有符合兑换条件的券。" : notice;
		}
		return new Advice(balance, redeemable, message);
	}

	private Advice matched(int balance, List<Option> options, JsonNode selection) {
		if (!selection.isArray()) throw new IllegalArgumentException("Invalid coupon selection");
		var matches = new LinkedHashSet<Option>();
		for (JsonNode number : selection) {
			if (number.isIntegralNumber() && number.canConvertToInt()
					&& number.intValue() >= 1 && number.intValue() <= options.size()) {
				matches.add(options.get(number.intValue() - 1));
			}
		}
		return new Advice(balance, List.copyOf(matches), matches.isEmpty() ? "当前兑换列表里没有找到这张券。" : null);
	}

	private record CatalogItem(int number, String couponName, BigDecimal discountAmount, BigDecimal discountRate) {}

	public record Advice(int balance, List<Option> options, String notice) {}
}
