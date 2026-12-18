package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.mapper.base.AiKnowledgeMapper;
import com.nex.nexmart.model.entity.ai.AiKnowledge;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class AiKnowledgeService {

	private static final int TOP_K = 3;
	private static final Set<String> BROAD_TERMS = Set.of("商品", "订单", "退款", "退货", "售后", "规则",
			"流程", "功能", "详情", "库存", "优惠", "客服", "图片", "商家", "拒绝", "地址", "取消", "购买", "兑换");
	private static final Pattern PRIVATE_FIELD = Pattern.compile(
			"(?:收货地址|详细地址|地址|收件人|收货人|联系人|手机号|电话号码|联系电话)\\s*[:：=是为]\\s*[^，,。；;？！?!\\r\\n]+");
	private static final Pattern RECIPIENT_NAME = Pattern.compile(
			"收件人\\h*(?!(?:怎么|如何|是谁|能否|可以))\\p{IsHan}{2,4}(?=\\h*(?:[，,。；;？！?!\\r\\n]|$))");
	private static final Pattern MOBILE_NUMBER = Pattern.compile(
			"(?<!\\d)(?:(?:手机号?|电话号码|联系电话|电话)\\h*[:：=]?\\h*)?(?:\\+86[\\h-]*)?"
					+ "1[3-9]\\d(?:[\\h-]*\\d){8}(?![\\h-]*\\d)");
	private static final Pattern STREET_ADDRESS = Pattern.compile(
			"(?<![^，,。；;？！?!\\r\\n])[^，,。；;？！?!\\r\\n]*"
					+ "(?:(?:路|街|巷)\\s*\\d+\\s*(?:号|弄)|\\d+\\s*(?:号楼|单元|室))[^，,。；;？！?!\\r\\n]*");
	private static final Pattern PRIVATE_ID = Pattern.compile(
			"(?i)(?:订单|退款(?:申请)?|售后|物流|运单)(?:编号|单号|号|id|[#＃])\\s*(?:是|为)?\\s*[:：=#＃]?\\s*[a-z0-9-]{1,64}"
					+ "|[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}"
					+ "|(?<![a-z0-9])(?=[a-z0-9-]{0,63}\\d)[a-z][a-z0-9-]{7,63}(?![a-z0-9])|\\d{7,}");

	private final AiKnowledgeMapper aiKnowledgeMapper;

	RagSearchResult lookup(RagRetrievalService rag, String topic) {
		String query = searchTopic(topic);
		String normalized = query.replaceAll("[\\s\\p{Punct}，。？！；、：]", "").toLowerCase(Locale.ROOT);
		if (normalized.length() < 2 || BROAD_TERMS.contains(normalized)) return RagSearchResult.fromHits(List.of());
		RagSearchResult indexed = rag.searchForAnswer(query, TOP_K);
		if (indexed.status() != RagSearchResult.Status.UNAVAILABLE) return indexed;
		try {
			List<RagHit> fallback = trustedKeywords(query);
			return fallback.isEmpty() ? indexed : RagSearchResult.fromHits(fallback);
		} catch (RuntimeException e) {
			log.warn("商城规则关键词检索不可用: {}", e.getClass().getSimpleName());
			return indexed;
		}
	}

	private List<RagHit> trustedKeywords(String query) {
		List<AiKnowledge> knowledgeList = aiKnowledgeMapper.selectList(
				new LambdaQueryWrapper<AiKnowledge>()
						.eq(AiKnowledge::getStatus, 1)
						.orderByDesc(AiKnowledge::getUpdatedAt)
		);
		return knowledgeList.stream()
				.filter(item -> StringUtils.hasText(item.getTitle()) && StringUtils.hasText(item.getContent()))
				.map(knowledge -> new ScoredKnowledge(knowledge, score(knowledge, query)))
				.filter(item -> item.score() > 0)
				.sorted(Comparator.comparingInt(ScoredKnowledge::score).reversed())
				.limit(TOP_K)
				.map(item -> {
					var rule = item.knowledge();
					return new RagHit(new RagChunk("knowledge:" + rule.getId(), rule.getTitle(), "ai_knowledge", 0,
							rule.getContent()), item.score());
				}).toList();
	}

	private int score(AiKnowledge knowledge, String query) {
		String title = knowledge.getTitle().toLowerCase(Locale.ROOT);
		String content = knowledge.getContent().toLowerCase(Locale.ROOT);
		String topic = query.toLowerCase(Locale.ROOT);
		return splitTags(knowledge.getTags()).stream()
				.map(tag -> tag.toLowerCase(Locale.ROOT))
				.distinct()
				.filter(tag -> tag.length() >= 2 && !BROAD_TERMS.contains(tag) && topic.contains(tag))
				.filter(tag -> title.contains(tag) || content.contains(tag))
				.mapToInt(tag -> tag.length() * (title.contains(tag) ? 2 : 1))
				.sum();
	}

	private List<String> splitTags(String tags) {
		if (!StringUtils.hasText(tags)) {
			return List.of();
		}
		return Arrays.stream(tags.split("[,，]"))
				.map(String::trim)
				.filter(StringUtils::hasText)
				.toList();
	}

	private static String searchTopic(String value) {
		if (value == null) return "";
		String query = STREET_ADDRESS.matcher(redactContactFields(value)).replaceAll(" ");
		return PRIVATE_ID.matcher(query).replaceAll(" ").replaceFirst("^[\\s，,；;]+", "").strip();
	}

	static String redactContactFields(String value) {
		String query = PRIVATE_FIELD.matcher(value).replaceAll(" ");
		query = RECIPIENT_NAME.matcher(query).replaceAll(" ");
		return MOBILE_NUMBER.matcher(query).replaceAll(" ");
	}

	private record ScoredKnowledge(AiKnowledge knowledge, int score) {
	}
}
