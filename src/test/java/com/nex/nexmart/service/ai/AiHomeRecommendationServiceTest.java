package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.intf.home.HomeSectionService;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationSource;
import com.nex.nexmart.service.intf.home.HomeSectionService.Recommendations;
import com.nex.nexmart.service.intf.home.HomeSectionService.PreferenceSignal;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationBasis;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiHomeRecommendationServiceTest {
	@Test
	void describesTheMatchedCategoryAndUsesTheDisplayedPrice() {
		ChatClient client = ChatClient.create(prompt -> {
			String input = prompt.getUserMessage().getText();
			assertTrue(input.contains("同属「耳机」分类"));
			assertTrue(input.contains("¥259"));
			assertFalse(input.contains("¥299"));
			return new ChatResponse(List.of(new Generation(new AssistantMessage("可以看看这款耳机的可折叠设计。"))));
		});

		var reason = service(RecommendationSource.PURCHASE_HISTORY, client).explain(7L, 91L, true);

		assertEquals(RecommendationSource.PURCHASE_HISTORY, reason.source());
		assertTrue(reason.facts().getFirst().contains("近期已完成购买"));
		assertEquals("可以看看这款耳机的可折叠设计。", reason.explanation());
	}

	@Test
	void retainsTrueSourcesWhenAiIsUnavailable() {
		ChatClient client = ChatClient.create(prompt -> { throw new IllegalStateException("offline"); });
		var popular = service(RecommendationSource.POPULAR, client).explain(7L, 91L, true);
		var manual = service(RecommendationSource.MANUAL, client).explain(7L, 91L, true);

		assertTrue(popular.facts().getFirst().contains("热门推荐"));
		assertFalse(popular.facts().getFirst().contains("购买"));
		assertEquals("这款商品由商城选入首页推荐位。", manual.facts().getFirst());
		assertNull(popular.explanation());
		assertNull(manual.explanation());
	}

	@Test
	void rejectsProductsOutsideTheCurrentAccountsRecommendationList() {
		var service = service(RecommendationSource.PURCHASE_HISTORY, null);

		assertThrows(BusinessException.class, () -> service.explain(7L, 92L, false));
	}

	@Test
	void providesTheInitialReasonWithoutCallingAi() {
		ChatClient failIfCalled = ChatClient.create(prompt -> { throw new AssertionError("Unexpected model call"); });
		var reason = service(RecommendationSource.PURCHASE_HISTORY, failIfCalled).explain(7L, 91L, false);

		assertTrue(reason.facts().getFirst().contains("同属「耳机」分类"));
		assertNull(reason.explanation());
	}

	private AiHomeRecommendationService service(RecommendationSource source, ChatClient client) {
		ProductVO product = ProductVO.builder().id(91L).name("轻便头戴耳机").description("耳罩可折叠。").categoryName("耳机")
				.price(new BigDecimal("299")).discountedPrice(new BigDecimal("259")).stock(2).sales(38).build();
		var section = (HomeSectionService) Proxy.newProxyInstance(HomeSectionService.class.getClassLoader(),
				new Class<?>[]{HomeSectionService.class}, (proxy, method, args) -> {
					assertEquals("getRecommendations", method.getName());
					assertEquals(7L, args[0]);
					var signals = source == RecommendationSource.PURCHASE_HISTORY ? List.of(PreferenceSignal.PURCHASE) : List.<PreferenceSignal>of();
					return new Recommendations(List.of(product), Map.of(product.getId(), new RecommendationBasis(source, signals)));
				});
		return new AiHomeRecommendationService(section, client, new ObjectMapper());
	}
}
