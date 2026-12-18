package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.ReviewMapper;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.review.Review;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiReviewSummaryServiceTest {
	private final ObjectMapper mapper = new ObjectMapper();
	private final AiReviewSummaryService service = new AiReviewSummaryService(null, null, null, mapper);

	@Test
	void mapsSampleNumbersToRealReviewIdsAndDeduplicatesReferences() throws Exception {
		var points = service.parsePoints(mapper.readTree("""
				{"points":[{"kind":"highlight","text":"有买家喜欢外观","sources":[2,2,1,9]},
				{"kind":"mixed","text":"样本中对尺寸看法不同","sources":[1,2]}]}
				"""), List.of(716L, 290L));
		assertEquals(2, points.size());
		assertEquals(List.of(290L, 716L), points.getFirst().reviewIds());
		assertEquals(List.of(716L, 290L), points.getLast().reviewIds());
	}

	@Test
	void rejectsUnsupportedPointsAndMixedOpinionsWithOnlyOneSource() throws Exception {
		assertNull(service.parsePoints(mapper.readTree("""
				{"points":[{"kind":"highlight","text":"未提供有效来源","sources":[0,3,1.5,"1"]},
				{"kind":"mixed","text":"只有一条来源","sources":[1,1]},
				{"kind":"unknown","text":"未定义分类","sources":[1]}]}
				"""), List.of(716L, 290L)));
		assertTrue(service.parsePoints(mapper.readTree("{\"points\":[]}"), List.of(716L)).isEmpty());
	}

	@Test
	void removesContactDetailsFromDisplayedPoints() throws Exception {
		var points = service.parsePoints(mapper.readTree("""
				{"points":[{"kind":"caution","text":"联系方式 buyer@example.test 或 13800138000","sources":[1]}]}
				"""), List.of(716L));
		assertEquals("联系方式 [联系方式已省略] 或 [联系方式已省略]", points.getFirst().text());
	}

	@Test
	void fiveStarShortReviewsRetainTheirRatingSummaryWhenNoSpecificPointsAreGenerated() {
		ChatClient client = ChatClient.create(prompt -> {
			assertTrue(prompt.getUserMessage().getText().contains("非常好"));
			return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"points\":[]}"))));
		});
		var summary = withTwoReviews(client).summarize(2L);
		assertEquals(2, summary.sampleSize());
		assertEquals(new AiReviewSummaryService.RatingCounts(2, 2, 0, 0), summary.ratings());
		assertTrue(summary.points().isEmpty());
	}

	@Test
	void structuredReviewUsesOnlyOneFormatCorrectionAndRetainsRealEvidence() throws Exception {
		String valid = "```json\n{\"points\":[{\"kind\":\"overall\",\"text\":\"买家表示满意\",\"sources\":[1,2]}]}\n```";
		for (var replies : List.of(List.of(valid), List.of("PRIVATE_RAW_REPLY", valid))) {
			try (var peer = new StructuredOutputPeer(replies.toArray(String[]::new))) {
				ChatClient client = peer.client();
				var summary = withTwoReviews(client).summarize(2L);
				assertEquals(List.of(new AiReviewSummaryService.Point("overall", "买家表示满意", List.of(12L, 5L))),
						summary.points());
				peer.assertStructuredRequests(replies.size());
				if (replies.size() == 2) {
					String correction = peer.requests.getLast().path("messages").get(1).path("content").asText();
					assertTrue(correction.contains("非常好"));
					assertFalse(correction.contains("PRIVATE_RAW_REPLY"));
				}
			}
		}
	}

	@Test
	void structuredReviewDistinguishesExhaustedFormatCorrectionsAndInvalidEvidence() throws Exception {
		for (var replies : List.of(List.of("{}", "{\"points\":\"invalid\"}"),
				List.of("{\"points\":[{\"kind\":\"highlight\",\"text\":\"错误引用\",\"sources\":[99]}]}"))) {
			try (var peer = new StructuredOutputPeer(replies.toArray(String[]::new))) {
				var summary = withTwoReviews(peer.client()).summarize(2L);
				assertNull(summary.points());
				assertEquals(2, summary.ratingTotal());
				peer.assertStructuredRequests(replies.size());
			}
		}
	}

	private AiReviewSummaryService withTwoReviews(ChatClient client) {
		return withReviews(client, List.of(review(12L, 5, "非常好"), review(5L, 5, "非常好")));
	}

	@Test
	void emptyReviewSampleDoesNotCallTheModel() throws Exception {
		try (var peer = new StructuredOutputPeer()) {
			var summary = withReviews(peer.client(), List.of()).summarize(2L);
			assertEquals(0, summary.sampleSize());
			assertEquals(0, summary.ratingTotal());
			assertTrue(summary.points().isEmpty());
			peer.assertStructuredRequests(0);
		}
	}

	private AiReviewSummaryService withReviews(ChatClient client, List<Review> sample) {
		MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "review-summary-test");
		assistant.setCurrentNamespace(ReviewMapper.class.getName());
		TableInfoHelper.initTableInfo(assistant, Review.class);
		Product product = new Product();
		product.setStatus(ProductStatusConstant.LISTED);
		ProductMapper products = readOnlyMapper(ProductMapper.class, "selectById", product);
		ReviewMapper reviews = (ReviewMapper) Proxy.newProxyInstance(ReviewMapper.class.getClassLoader(),
				new Class<?>[]{ReviewMapper.class}, (proxy, method, args) -> {
					var query = (com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?>) args[0];
					query.getSqlSegment();
					var bounds = query.getParamNameValuePairs().values();
					int minimum = bounds.contains(4) ? 4 : bounds.contains(3) ? 3 : 1;
					int maximum = bounds.contains(2) ? 2 : bounds.contains(3) ? 3 : 5;
					var matching = sample.stream().filter(r -> r.getRating() >= minimum && r.getRating() <= maximum).toList();
					return method.getName().equals("selectCount") ? (long) matching.size() : matching;
				});
		return new AiReviewSummaryService(products, reviews, client, mapper);
	}

	@Test
	void generalPositiveImpressionsMayBeSummarizedWithTheOriginalReviewLinks() throws Exception {
		var points = service.parsePoints(mapper.readTree("""
				{"points":[{"kind":"overall","text":"两条评价均对商品表示满意","sources":[1,2]}]}
				"""), List.of(12L, 5L));
		assertEquals(List.of(new AiReviewSummaryService.Point("overall", "两条评价均对商品表示满意", List.of(12L, 5L))), points);
	}

	private Review review(Long id, int rating, String content) {
		Review review = new Review();
		review.setId(id);
		review.setRating(rating);
		review.setContent(content);
		return review;
	}

	private <T> T readOnlyMapper(Class<T> mapper, String methodName, Object result) {
		return mapper.cast(Proxy.newProxyInstance(mapper.getClassLoader(), new Class<?>[]{mapper}, (proxy, method, args) -> {
			assertEquals(methodName, method.getName());
			return result;
		}));
	}
}
