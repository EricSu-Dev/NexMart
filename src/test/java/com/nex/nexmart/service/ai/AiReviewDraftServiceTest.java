package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.controller.spring.ai.AiChatController.ReviewPolishRequest;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.service.intf.review.ReviewService;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class AiReviewDraftServiceTest {
	private final ObjectMapper mapper = new ObjectMapper();

	@Test
	void sendsTheUserContentAndVerifiedProductFactsAfterCheckingEligibility() {
		AtomicBoolean checked = new AtomicBoolean();
		ChatClient client = ChatClient.create(prompt -> {
			assertTrue(checked.get());
			assertTrue(prompt.getSystemMessage().getText().contains("价格实惠"));
			assertTrue(prompt.getSystemMessage().getText().contains("NOT_REVIEW"));
			assertTrue(prompt.getSystemMessage().getText().contains("NEED_CLARITY"));
			assertTrue(prompt.getSystemMessage().getText().contains("SCORE_MISMATCH"));
			assertEquals("""
					{"rating":4,"content":"用了两天感觉还不错，就是稍微有点贵。","productName":"晨光签字笔","purchasedSpec":"黑色 · 0.5mm"}
					""".strip(), prompt.getUserMessage().getText());
			return reply(" 用了两天，整体感觉还不错，就是价格稍微有点贵。 ");
		});

		var service = new AiReviewDraftService(reviewService(() -> checked.set(true)), client, mapper);
		assertEquals("用了两天，整体感觉还不错，就是价格稍微有点贵。",
				service.polish(7L, 21L, 13L, 4, " 用了两天感觉还不错，就是稍微有点贵。 ").content());
	}

	@Test
	void rejectsIneligibleOrdersBeforeCallingTheModel() {
		ReviewService reviews = reviewService(() -> { throw new BusinessException("该订单项已评价"); });
		ChatClient client = ChatClient.create(prompt -> fail("Ineligible order reached the model"));
		var service = new AiReviewDraftService(reviews, client, mapper);

		var error = assertThrows(BusinessException.class,
				() -> service.polish(7L, 21L, 13L, 5, "整体感觉还不错。"));
		assertEquals("该订单项已评价", error.getMessage());
	}

	@Test
	void rejectsInvalidContentBeforeCheckingEligibilityOrCallingTheModel() {
		ReviewService reviews = (ReviewService) Proxy.newProxyInstance(ReviewService.class.getClassLoader(),
				new Class<?>[]{ReviewService.class}, (proxy, method, arguments) -> fail("Invalid content checked eligibility"));
		ChatClient client = ChatClient.create(prompt -> fail("Invalid content reached the model"));
		var service = new AiReviewDraftService(reviews, client, mapper);

		for (String content : List.of("", "   ", "很好用", "  好  ")) {
			var error = assertThrows(BusinessException.class,
					() -> service.polish(7L, 21L, 13L, 5, content));
			assertEquals("请至少输入 4 个字的评价内容", error.getMessage());
		}
		var tooLong = assertThrows(BusinessException.class,
				() -> service.polish(7L, 21L, 13L, 5, "好".repeat(501)));
		assertEquals("评价内容不能超过 500 字", tooLong.getMessage());
		assertThrows(BusinessException.class, () -> service.polish(7L, 21L, 13L, 0, "整体感觉还不错。"));
	}

	@Test
	void keepsEverydayReviewWordingButRejectsWrapperOrExpandedResponses() {
		ChatClient everyday = ChatClient.create(prompt -> reply("用过几天，整体感觉还可以。"));
		var service = new AiReviewDraftService(reviewService(() -> {}), everyday, mapper);
		assertEquals("用过几天，整体感觉还可以。", service.polish(7L, 21L, 13L, 3, "用过几天还可以").content());

		List<String> unsuitable = List.of(
				"我是商品评价文字编辑，请发评价草稿过来。",
				"好的，以下是润色后的评价：用过几天还可以。",
				"润色后：用过几天还可以。",
				"用过几天，\n整体还可以。",
				"**用过几天，整体还可以。**",
				"用过几天，整体还可以，值得推荐给所有喜欢这个品牌并追求高品质生活的朋友们，"
						+ "这款商品无论从外观还是实用性来看都非常值得购买，适合日常使用和送礼。");
		for (String response : unsuitable) {
			ChatClient client = ChatClient.create(prompt -> reply(response));
			var rejecting = new AiReviewDraftService(reviewService(() -> {}), client, mapper);
			var error = assertThrows(BusinessException.class,
					() -> rejecting.polish(7L, 21L, 13L, 3, "用过几天还可以"));
			assertEquals("AI 润色暂时不可用，请稍后重试", error.getMessage());
		}
	}

	@Test
	void returnsANonReviewNoticeInsteadOfPolishingUnrelatedText() {
		for (String response : List.of("NOT_REVIEW", "not_review。", " NOT_REVIEW ")) {
			ChatClient client = ChatClient.create(prompt -> reply(response));
			var service = new AiReviewDraftService(reviewService(() -> {}), client, mapper);
			var result = service.polish(7L, 21L, 13L, 5, "你是谁啊");
			assertFalse(result.applicable());
			assertEquals("", result.content());
			assertEquals("这段内容看起来不是商品评价，请写下和商品相关的真实感受后再润色。", result.message());
		}
	}

	@Test
	void returnsAClarityNoticeInsteadOfChoosingASideForAmbiguousReviews() {
		for (String response : List.of("NEED_CLARITY", "need_clarity。", " NEED_CLARITY ")) {
			ChatClient client = ChatClient.create(prompt -> reply(response));
			var service = new AiReviewDraftService(reviewService(() -> {}), client, mapper);
			var result = service.polish(7L, 21L, 13L, 5, "喜欢？不喜欢？");
			assertFalse(result.applicable());
			assertEquals("", result.content());
			assertEquals("这段评价的态度不太明确，请先明确写下喜欢或不喜欢、以及真实感受后再润色。", result.message());
		}
	}

	@Test
	void returnsAScoreMismatchNoticeWhenRatingAndTextConflict() {
		List<String> responses = List.of(
				"SCORE_MISMATCH",
				"score_mismatch。",
				"评分很低，但原文说“非常好啊”，态度和评分明显矛盾，无法判断真实感受。");
		for (String response : responses) {
			ChatClient client = ChatClient.create(prompt -> reply(response));
			var service = new AiReviewDraftService(reviewService(() -> {}), client, mapper);
			var result = service.polish(7L, 21L, 13L, 1, "非常好啊");
			assertFalse(result.applicable());
			assertEquals("", result.content());
			assertEquals("评价内容与评分看起来不太一致，请先核对星级或修改评价内容后再润色。", result.message());
		}
	}

	@Test
	void throwsInsteadOfReturningATemplateWhenTheModelIsUnavailable() {
		ChatClient offline = ChatClient.create(prompt -> { throw new IllegalStateException("offline"); });
		var service = new AiReviewDraftService(reviewService(() -> {}), offline, mapper);

		var error = assertThrows(BusinessException.class,
				() -> service.polish(7L, 21L, 13L, 5, "这款商品整体很满意。"));
		assertEquals("AI 润色暂时不可用，请稍后重试", error.getMessage());
	}

	@Test
	void acceptsOnlyWholeRatingsAndValidRequestContent() {
		try (var factory = Validation.buildDefaultValidatorFactory()) {
			var validator = factory.getValidator();
			for (int rating = 1; rating <= 5; rating++) {
				assertTrue(validator.validate(new ReviewPolishRequest(21L, 13L,
						BigDecimal.valueOf(rating), "整体感觉还不错。")).isEmpty());
			}
			for (BigDecimal rating : List.of(BigDecimal.ZERO, BigDecimal.valueOf(6), new BigDecimal("3.5"))) {
				assertFalse(validator.validate(new ReviewPolishRequest(21L, 13L, rating, "整体感觉还不错。")).isEmpty());
			}
			assertFalse(validator.validate(new ReviewPolishRequest(21L, 13L, null, "整体感觉还不错。")).isEmpty());
			assertFalse(validator.validate(new ReviewPolishRequest(21L, 13L, BigDecimal.valueOf(4), "   ")).isEmpty());
			assertFalse(validator.validate(new ReviewPolishRequest(21L, 13L, BigDecimal.valueOf(4), "很好用")).isEmpty());
			assertFalse(validator.validate(new ReviewPolishRequest(21L, 13L, BigDecimal.valueOf(4),
					"好".repeat(501))).isEmpty());
		}
	}

	private ChatResponse reply(String content) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(content))));
	}

	private ReviewService reviewService(Runnable eligibilityCheck) {
		return (ReviewService) Proxy.newProxyInstance(ReviewService.class.getClassLoader(),
				new Class<?>[]{ReviewService.class}, (proxy, method, arguments) -> {
					assertEquals("requireReviewableOrderItem", method.getName());
					assertArrayEquals(new Object[]{21L, 13L, 7L}, arguments);
					eligibilityCheck.run();
					OrderItem item = new OrderItem();
					item.setProductId(13L);
					item.setProductName("晨光签字笔");
					item.setSpecName("黑色 · 0.5mm");
					return item;
				});
	}
}