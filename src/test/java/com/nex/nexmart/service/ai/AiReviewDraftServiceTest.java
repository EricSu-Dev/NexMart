package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.controller.spring.ai.AiChatController.ReviewDraftRequest;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.service.intf.product.ProductService;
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
	void sendsTheRatingAndVerifiedProductFactsAfterCheckingEligibility() {
		AtomicBoolean checked = new AtomicBoolean();
		ChatClient client = ChatClient.create(prompt -> {
			assertTrue(checked.get());
			assertEquals("""
					{"rating":4,"productName":"晨光签字笔","purchasedSpec":"黑色 · 0.5mm","catalogDescription":"适用于日常书写。"}
					""".strip(), prompt.getUserMessage().getText());
			return reply(" 对这款黑色签字笔整体挺满意的。 ");
		});

		var service = new AiReviewDraftService(reviewService(() -> checked.set(true)), catalog(), client, mapper);
		assertEquals("对这款黑色签字笔整体挺满意的。", service.generate(7L, 21L, 13L, 4).content());
	}

	@Test
	void rejectsIneligibleOrdersBeforeCallingTheModel() {
		ReviewService reviews = reviewService(() -> { throw new BusinessException("该订单项已评价"); });
		ChatClient client = ChatClient.create(prompt -> fail("Ineligible order reached the model"));
		var service = new AiReviewDraftService(reviews, null, client, mapper);

		var error = assertThrows(BusinessException.class, () -> service.generate(7L, 21L, 13L, 5));
		assertEquals("该订单项已评价", error.getMessage());
	}

	@Test
	void usesAPolarityAppropriateDraftWhenTheResponseIsUnsuitableOrUnavailable() {
		for (String response : List.of("我是商品评价文字编辑，请发评价草稿过来。", "这款签字笔整体满意，书写体验很好。")) {
			ChatClient client = ChatClient.create(prompt -> reply(response));
			var service = new AiReviewDraftService(reviewService(() -> {}), catalog(), client, mapper);
			assertEquals("对这件商品很不满意。", service.generate(7L, 21L, 13L, 1).content());
			assertEquals("对这件商品很满意。", service.generate(7L, 21L, 13L, 5).content());
		}

		ChatClient offline = ChatClient.create(prompt -> { throw new IllegalStateException("offline"); });
		var offlineService = new AiReviewDraftService(reviewService(() -> {}), catalog(), offline, mapper);
		assertEquals("对这件商品的整体评价一般。", offlineService.generate(7L, 21L, 13L, 3).content());
	}

	@Test
	void acceptsOnlyWholeRatingsFromOneToFive() {
		try (var factory = Validation.buildDefaultValidatorFactory()) {
			var validator = factory.getValidator();
			for (int rating = 1; rating <= 5; rating++) {
				assertTrue(validator.validate(new ReviewDraftRequest(21L, 13L, BigDecimal.valueOf(rating))).isEmpty());
			}
			for (BigDecimal rating : List.of(BigDecimal.ZERO, BigDecimal.valueOf(6), new BigDecimal("3.5"))) {
				assertFalse(validator.validate(new ReviewDraftRequest(21L, 13L, rating)).isEmpty());
			}
			assertFalse(validator.validate(new ReviewDraftRequest(21L, 13L, null)).isEmpty());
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

	private ProductService catalog() {
		return (ProductService) Proxy.newProxyInstance(ProductService.class.getClassLoader(),
				new Class<?>[]{ProductService.class}, (proxy, method, arguments) -> {
					assertEquals("getById", method.getName());
					assertArrayEquals(new Object[]{13L}, arguments);
					Product product = new Product();
					product.setDescription("适用于日常书写。");
					return product;
				});
	}
}
