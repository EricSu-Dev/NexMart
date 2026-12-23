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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiReviewSummaryServiceTest {
	private final ObjectMapper mapper = new ObjectMapper();
	private final AiReviewSummaryService service = new AiReviewSummaryService(null, null, null, mapper);
	private final AiReviewSummaryService.RatingCounts positiveRatings = new AiReviewSummaryService.RatingCounts(2, 2, 0, 0);

	@Test
	void samplesByRatingShareAndStillKeepsRareRatingGroups() {
		assertArrayEquals(new int[]{18, 1, 1}, AiReviewSummaryService.sampleQuotas(96, 3, 1, 20));
		assertArrayEquals(new int[]{4, 3, 13}, AiReviewSummaryService.sampleQuotas(6, 4, 18, 20));
		assertArrayEquals(new int[]{10, 0, 10}, AiReviewSummaryService.sampleQuotas(50, 0, 50, 20));
		assertArrayEquals(new int[]{2, 1, 1}, AiReviewSummaryService.sampleQuotas(2, 1, 1, 20));
	}

	@Test
	void verdictUsesFullRatingDistributionInsteadOfSampleMood() {
		assertEquals("positive", AiReviewSummaryService.verdict(new AiReviewSummaryService.RatingCounts(85, 96, 3, 1)));
		assertEquals("negative", AiReviewSummaryService.verdict(new AiReviewSummaryService.RatingCounts(0, 6, 4, 18)));
		assertEquals("balanced", AiReviewSummaryService.verdict(new AiReviewSummaryService.RatingCounts(10, 60, 20, 20)));
		assertEquals("balanced", AiReviewSummaryService.verdict(new AiReviewSummaryService.RatingCounts(0, 0, 0, 0)));
	}

	@Test
	void mapsOverallAndDetailNumbersToRealReviewIdsAndDeduplicatesSources() throws Exception {
		List<Review> sample = List.of(review(716L, 5, "很好"), review(290L, 5, "不错"));
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"买家对商品表示满意","overallSources":[2,2,1,9],
				"points":[{"kind":"highlight","text":"有买家喜欢外观","sources":[2,2,1,9]}]}
				"""), sample, positiveRatings, "positive");
		assertEquals(2, points.size());
		assertEquals("overall", points.getFirst().kind());
		assertEquals(List.of(290L, 716L), points.getFirst().reviewIds());
		assertEquals(List.of(290L, 716L), points.getLast().reviewIds());
	}

	@Test
	void dropsInvalidPointsAndMixedOpinionsWithOnlyOneSide() throws Exception {
		List<Review> sample = List.of(review(1L, 5, "好"), review(2L, 5, "不错"), review(3L, 2, "偏甜"));
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"整体评价不错","overallSources":[1],
				"points":[{"kind":"highlight","text":"未提供有效来源","sources":[0,4,1.5,"1"]},
				{"kind":"mixed","text":"只有一条负面来源","sources":[1,2,3]},
				{"kind":"unknown","text":"未定义分类","sources":[1]}]}
				"""), sample, positiveRatings, "positive");
		assertEquals(1, points.size());
		assertEquals("overall", points.getFirst().kind());
	}

	@Test
	void mixedRequiresTwoPositiveAndTwoNegativeSources() throws Exception {
		List<Review> sample = List.of(review(1L, 5, "甜度刚好"), review(2L, 4, "不会太甜"),
				review(3L, 2, "甜得发腻"), review(4L, 1, "太甜了"));
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"口碑中等，甜度争议较大","overallSources":[1,3],
				"points":[{"kind":"mixed","text":"2条认为甜度刚好，2条认为偏甜","sources":[1,2,3,4]}]}
				"""), sample, new AiReviewSummaryService.RatingCounts(0, 2, 0, 2), "balanced");
		assertEquals(2, points.size());
		assertEquals("mixed", points.getLast().kind());
		assertEquals(List.of(1L, 2L, 3L, 4L), points.getLast().reviewIds());
	}

	@Test
	void positiveVerdictDropsSingleSourceCautionAndUnbalancedMixed() throws Exception {
		List<Review> sample = List.of(review(1L, 5, "分量实在"), review(2L, 5, "好吃"),
				review(3L, 5, "酥脆"), review(4L, 5, "不错"), review(5L, 2, "糖霜偏厚"));
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"整体口碑很好，好评占比较高","overallSources":[1],
				"points":[
				{"kind":"caution","text":"有评价提到糖霜偏厚","sources":[5]},
				{"kind":"mixed","text":"糖霜看法分歧","sources":[1,2,3,5]},
				{"kind":"highlight","text":"2条评价认可分量实在","sources":[1,2]},
				{"kind":"caution","text":"2条评价提到吃多了会有点干","sources":[3,4]}]}
				"""), sample, new AiReviewSummaryService.RatingCounts(4, 4, 0, 1), "positive");
		assertEquals(List.of("overall", "highlight", "caution"),
				points.stream().map(AiReviewSummaryService.Point::kind).toList());
	}

	@Test
	void negativeVerdictRequiresRepeatedPraiseAndKeepsGroundedIssues() throws Exception {
		List<Review> sample = List.of(review(1L, 5, "清爽"), review(2L, 4, "尝鲜合适"), review(3L, 1, "香精感重"),
				review(4L, 2, "太甜"), review(5L, 1, "不好喝"), review(6L, 2, "茶味怪"), review(7L, 5, "气泡足"));
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"整体口碑较差，不推荐盲目购买","overallSources":[3,4],
				"points":[
				{"kind":"highlight","text":"2条评价认为尝鲜合适","sources":[1,2]},
				{"kind":"highlight","text":"部分好评认为口感清爽","sources":[1,2,7]},
				{"kind":"highlight","text":"部分好评认为气泡足","sources":[1,2,7]},
				{"kind":"mixed","text":"甜度看法分化","sources":[1,2,3]},
				{"kind":"mixed","text":"味道看法分化","sources":[1,2,3,4]},
				{"kind":"caution","text":"3条评价提到香精感明显","sources":[3,4,5]}]}
				"""), sample, new AiReviewSummaryService.RatingCounts(1, 3, 0, 4), "negative");
		assertEquals(List.of("overall", "highlight", "mixed", "caution"),
				points.stream().map(AiReviewSummaryService.Point::kind).toList());
	}

	@Test
	void removesContactDetailsAndDuplicateTextFromOverallAndPoints() throws Exception {
		List<Review> sample = List.of(review(1L, 5, "很好"), review(2L, 5, "不错"));
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"联系方式 buyer@example.test 或 13800138000","overallSources":[1],
				"points":[{"kind":"highlight","text":"联系方式 buyer@example.test 或 13800138000","sources":[1,2]},
				{"kind":"caution","text":"2条评价提到口感偏干，联系 13800138000","sources":[1,2]}]}
				"""), sample, positiveRatings, "positive");
		assertEquals(2, points.size());
		assertEquals("联系方式 [联系方式已省略] 或 [联系方式已省略]", points.getFirst().text());
		assertEquals("2条评价提到口感偏干，联系 [联系方式已省略]", points.getLast().text());
	}

	@Test
	void fallsBackToRatingFactsWhenOverallTextIsEmpty() throws Exception {
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"","overallSources":[],"points":[]}
				"""), List.of(review(1L, 5, "很好")), positiveRatings, "positive");
		assertEquals(1, points.size());
		assertTrue(points.getFirst().text().contains("好评占 100%"));
		assertTrue(points.getFirst().text().contains("整体口碑很好"));
		assertTrue(points.getFirst().reviewIds().isEmpty());
	}

	@Test
	void generalPositiveImpressionsMayBeSummarizedWithTheOriginalReviewLinks() throws Exception {
		var points = service.parseSummary(mapper.readTree("""
				{"overall":"两条评价均对商品表示满意","overallSources":[1,2],"points":[]}
				"""), List.of(review(12L, 5, "非常好"), review(5L, 5, "非常好")), positiveRatings, "positive");
		assertEquals(List.of(new AiReviewSummaryService.Point("overall", "两条评价均对商品表示满意", List.of(12L, 5L))), points);
	}

	@Test
	void fiveStarShortReviewsUseRatingOverviewAndLeaveDetailPointsEmpty() {
		ChatClient client = ChatClient.create(prompt -> {
			String user = prompt.getUserMessage().getText();
			assertTrue(user.contains("非常好"));
			assertTrue(user.contains("\"verdict\":\"positive\""));
			assertTrue(user.contains("\"positivePercent\":100.0"));
			return new ChatResponse(List.of(new Generation(new AssistantMessage(
					"{\"overall\":\"两条评价均为 5 星，整体反馈正面。\",\"overallSources\":[1,2],\"points\":[]}"))));
		});
		var summary = withTwoReviews(client).summarize(2L);
		assertEquals(2, summary.sampleSize());
		assertEquals(new AiReviewSummaryService.RatingCounts(2, 2, 0, 0), summary.ratings());
		assertEquals("positive", summary.verdict());
		assertEquals(1, summary.points().size());
		assertEquals("overall", summary.points().getFirst().kind());
	}

	@Test
	void structuredReviewUsesOnlyOneFormatCorrectionAndRetainsRealEvidence() throws Exception {
		String valid = "```json\n{\"overall\":\"买家表示满意\",\"overallSources\":[1,2],"
				+ "\"points\":[{\"kind\":\"highlight\",\"text\":\"外观不错\",\"sources\":[1,2]}]}\n```";
		for (var replies : List.of(List.of(valid), List.of("PRIVATE_RAW_REPLY", valid))) {
			try (var peer = new StructuredOutputPeer(replies.toArray(String[]::new))) {
				ChatClient client = peer.client();
				var summary = withTwoReviews(client).summarize(2L);
				assertEquals(List.of(
						new AiReviewSummaryService.Point("overall", "买家表示满意", List.of(12L, 5L)),
						new AiReviewSummaryService.Point("highlight", "外观不错", List.of(12L, 5L))
				), summary.points());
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
		for (var replies : List.of(List.of("{}", "{\"overall\":\"有评价\",\"overallSources\":[],\"points\":\"invalid\"}"),
				List.of("{\"overall\":\"错误引用\",\"overallSources\":[99],\"points\":[{\"kind\":\"highlight\",\"text\":\"错误引用\",\"sources\":[99]}]}"))) {
			try (var peer = new StructuredOutputPeer(replies.toArray(String[]::new))) {
				var summary = withTwoReviews(peer.client()).summarize(2L);
				assertNull(summary.points());
				assertEquals(2, summary.ratingTotal());
				assertEquals("positive", summary.verdict());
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
			assertEquals("balanced", summary.verdict());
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
					var bounds = query.getParamNameValuePairs().values().stream()
							.filter(Integer.class::isInstance).map(Integer.class::cast).toList();
					int minimum = bounds.stream().mapToInt(Integer::intValue).min().orElse(1);
					int maximum = bounds.stream().mapToInt(Integer::intValue).max().orElse(5);
					var matching = sample.stream().filter(r -> r.getRating() >= minimum && r.getRating() <= maximum).toList();
					return method.getName().equals("selectCount") ? (long) matching.size() : matching;
				});
		return new AiReviewSummaryService(products, reviews, client, mapper);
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