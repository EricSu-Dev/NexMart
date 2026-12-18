package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.nex.nexmart.model.vo.product.ProductPriceComparisonVO;
import com.nex.nexmart.service.impl.product.ProductPriceComparisonService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
@Slf4j
public class AiPriceComparisonService {
	private static final AiStructuredOutput OUTPUT = new AiStructuredOutput(ModelExplanation.class);
	private final ProductPriceComparisonService productPriceComparisonService;
	private final ChatClient chatClient;

	public Analysis analyze(Long productId) {
		ProductPriceComparisonVO comparison = productPriceComparisonService.compare(productId);
		if (comparison.sampleSize() == 0) {
			return new Analysis(comparison, null);
		}

		String facts = "当前价：%s 元；样本数：%d；最低价：%s 元；中位价：%s 元；最高价：%s 元；当前价减中位价：%s 元。"
				.formatted(comparison.currentPrice().toPlainString(), comparison.sampleSize(),
						comparison.lowestPrice().toPlainString(), comparison.medianPrice().toPlainString(),
						comparison.highestPrice().toPlainString(), comparison.differenceFromMedian().toPlainString());
		try {
			var reply = OUTPUT.call(chatClient, """
							你是商城的价格解读助手。根据给出的数字，用简短的中文说明当前价相对站内样本的位置。
							样本是同分类的在售有货商品，可能规格各异。价格包含当前商品促销，不含领券、秒杀和运费。
							只解释该样本，不能推断全网价格、同款最低价、历史价格、品牌或商品品质。
							样本很少时说明参考范围有限。最多两句话，不用 Markdown，不重复报价。
							只返回一个包含 explanation 字符串的 JSON 对象。
							""", facts);
			String explanation = reply == null ? null : reply.path("explanation").textValue();
			return new Analysis(comparison, StringUtils.hasText(explanation) ? explanation.strip() : null);
		} catch (JsonProcessingException | RuntimeException ex) {
			log.warn("价格解读生成失败：{}", ex.getClass().getSimpleName());
			return new Analysis(comparison, null);
		}
	}

	private record ModelExplanation(@JsonProperty(required = true) String explanation) {}

	public record Analysis(ProductPriceComparisonVO comparison, String explanation) {}
}
