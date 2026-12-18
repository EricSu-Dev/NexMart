package com.nex.nexmart.service.ai;

import com.nex.nexmart.model.vo.product.ProductPriceComparisonVO;
import com.nex.nexmart.service.impl.product.ProductPriceComparisonService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AiPriceComparisonServiceTest {
	private static final ProductPriceComparisonVO COMPARISON = new ProductPriceComparisonVO(
			new BigDecimal("329"), 3, new BigDecimal("300"), new BigDecimal("350"),
			new BigDecimal("400"), new BigDecimal("-21"),
			List.of(new ProductPriceComparisonVO.ReferenceProduct(10L, "样本", new BigDecimal("350"))));

	@Test
	void returnsStructuredExplanationAsTextAndLeavesSharedClientUnconstrained() throws Exception {
		try (var peer = new StructuredOutputPeer("{\"explanation\":\"  低于样本中位价，参考范围有限。  \"}", "普通回答")) {
			ChatClient client = peer.client();
			var analysis = service(client, COMPARISON).analyze(7L);
			assertSame(COMPARISON, analysis.comparison());
			assertEquals("低于样本中位价，参考范围有限。", analysis.explanation());
			peer.assertStructuredRequests(1);
			String facts = peer.requests.getFirst().path("messages").get(1).path("content").asText();
			assertTrue(facts.contains("当前价：329"));
			assertTrue(facts.contains("当前价减中位价：-21"));

			String question = "普通问题 {sku}\n第二行";
			assertEquals("普通回答", client.prompt().user(question).call().content());
			assertEquals(2, peer.requests.size());
			var ordinary = peer.requests.getLast();
			assertFalse(ordinary.hasNonNull("response_format"));
			assertEquals(1, ordinary.path("messages").size());
			assertEquals(question, ordinary.path("messages").get(0).path("content").asText());
		}
	}

	@Test
	void preservesComparisonWhenTheExplanationIsInvalidOrBlank() throws Exception {
		try (var peer = new StructuredOutputPeer("明文解读", "{\"explanation\":7}", "{\"explanation\":\" \"}")) {
			var service = service(peer.client(), COMPARISON);
			assertEquals(new AiPriceComparisonService.Analysis(COMPARISON, null), service.analyze(7L));
			peer.assertStructuredRequests(2);
			assertEquals(new AiPriceComparisonService.Analysis(COMPARISON, null), service.analyze(7L));
			peer.assertStructuredRequests(3);
		}
	}

	@Test
	void skipsTheModelWhenThereAreNoSamples() throws Exception {
		try (var peer = new StructuredOutputPeer()) {
			var empty = new ProductPriceComparisonVO(new BigDecimal("329"), 0, null, null, null, null, List.of());
			assertEquals(new AiPriceComparisonService.Analysis(empty, null), service(peer.client(), empty).analyze(7L));
			peer.assertStructuredRequests(0);
		}
	}

	@Test
	void timeoutAndUnauthorizedDoNotTriggerFormatCorrection() throws Exception {
		try (var timeout = new StructuredOutputPeer(200, true, "{\"explanation\":\"迟到的回答\"}");
		     var unauthorized = new StructuredOutputPeer(401, false)) {
			for (var peer : List.of(timeout, unauthorized)) {
				var analysis = service(peer.client(500), COMPARISON).analyze(7L);
				assertEquals(new AiPriceComparisonService.Analysis(COMPARISON, null), analysis);
				peer.assertStructuredRequests(1);
			}
		}
	}

	private AiPriceComparisonService service(ChatClient client, ProductPriceComparisonVO comparison) {
		var prices = new ProductPriceComparisonService(null, null) {
			@Override
			public ProductPriceComparisonVO compare(Long productId) {
				assertEquals(7L, productId);
				return comparison;
			}
		};
		return new AiPriceComparisonService(prices, client);
	}
}
