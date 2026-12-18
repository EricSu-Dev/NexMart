package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.vo.CartVO;
import com.nex.nexmart.model.vo.checkinPoint.PointsRedemptionVO;
import com.nex.nexmart.model.vo.checkinPoint.PointsRedemptionVO.Option;
import com.nex.nexmart.service.ai.intent.CartIntentHandler;
import com.nex.nexmart.service.ai.intent.CategoryIntentHandler;
import com.nex.nexmart.service.ai.intent.PointsMallIntentHandler;
import com.nex.nexmart.service.intf.CartItemService;
import com.nex.nexmart.service.intf.CategoryService;
import com.nex.nexmart.service.intf.PointsMallItemService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiShoppingQueriesTest {
	@Test
	void cartUsesBothProductAndSpecStocksAndHandlesUnknownStock() {
		var items = List.of(
				CartVO.builder().productName("总库存不足").productStatus(1).quantity(3).stock(2).specId(1L).specStock(5).build(),
				CartVO.builder().productName("规格不足").productStatus(1).quantity(3).stock(5).specId(2L).specStock(2).build(),
				CartVO.builder().productName("正好足够").productStatus(1).quantity(2).stock(2).specId(3L).specStock(5).build(),
				CartVO.builder().productName("库存未知").productStatus(1).quantity(1).stock(null).specId(4L).specStock(5).build(),
				CartVO.builder().productName("规格售空").productStatus(1).quantity(1).stock(null).specId(5L).specStock(0).build(),
				CartVO.builder().productName("失效规格").productStatus(1).quantity(1).stock(5).specId(6L).specMissing(true).build(),
				CartVO.builder().productName("无规格").productStatus(1).quantity(2).stock(1).build());
		String result = new CartIntentHandler(readOnly(CartItemService.class, "listCart", 7L, items)).handle(null, 7L);
		assertTrue(result.contains("总库存不足 × 3，库存不足，目前剩余 2 件"));
		assertTrue(result.contains("规格不足 × 3，库存不足，目前剩余 2 件"));
		assertTrue(result.contains("正好足够 × 2"));
		assertFalse(result.contains("正好足够 × 2，库存不足"));
		assertTrue(result.contains("库存未知 × 1，库存暂不可核实"));
		assertTrue(result.contains("规格售空 × 1，商品或规格已售空"));
		assertTrue(result.contains("失效规格 × 1，商品规格已失效"));
		assertTrue(result.contains("无规格 × 2，库存不足，目前剩余 1 件"));
	}
	@Test
	void cartPrioritizesUnavailableItemsAndReportsSpecStockAndPromotion() {
		var ordinary = CartVO.builder().productName("普通商品").productStatus(1).quantity(1).stock(10).build();
		var shortage = CartVO.builder().productName("耳机").productStatus(1).quantity(3).stock(99)
				.specId(9L).specName("黑色").specStock(2).price(new java.math.BigDecimal("199"))
				.discountedPrice(new java.math.BigDecimal("159")).build();
		var removed = CartVO.builder().productName("键盘").productStatus(0).quantity(1).stock(10).build();
		var items = new ArrayList<CartVO>();
		for (int index = 0; index < 12; index++) items.add(ordinary);
		items.add(shortage);
		items.add(removed);
		String result = new CartIntentHandler(readOnly(CartItemService.class, "listCart", 7L, items)).handle(null, 7L);
		assertTrue(result.contains("2 条需要注意"));
		assertTrue(result.contains("耳机 · 黑色 × 3，库存不足，目前剩余 2 件"));
		assertTrue(result.contains("当前促销价 159 元/件"));
		assertTrue(result.contains("键盘 × 1，商品已下架"));
	}

	@Test
	void chatReadsTheCorrectAccountAndReusesThePointsMallDecision() throws Exception {
		Category category = new Category();
		category.setName("办公文具");
		var cartItem = CartVO.builder().productName("签字笔").specName("黑色").quantity(2).build();
		var cart = readOnly(CartItemService.class, "listCart", 7L, List.of(cartItem));
		var categories = readOnly(CategoryService.class, "selectList", UserRoleConstants.ROLE_USER, List.of(category));
		var available = new Option(101L, "文具券", null, null, 30, 0, true, null, null);
		var blocked = new Option(102L, "数码券", null, null, 80, 30, false, "券已被领完", null);
		var mall = readOnly(PointsMallItemService.class, "getRedemptionOptions", 7L,
				new PointsRedemptionVO(50, List.of(available, blocked)));
		var mapper = new ObjectMapper();
		var pointsMall = new AiPointsMallService(mall, ChatClient.create(prompt -> {
			assertTrue(prompt.getUserMessage().getText().contains("还差多少积分"));
			return reply("{\"mode\":\"MATCHED\",\"numbers\":[2]}");
		}), mapper);
		var classifier = new AiIntentClassifier(ChatClient.create(prompt -> {
			String question = prompt.getUserMessage().getText();
			String intents = question.contains("购物车") ? "\"query_cart\"" : question.contains("分类")
					? "\"query_category\"" : "\"query_points\",\"query_points_mall\"";
			return reply("{\"intents\":[" + intents + "],\"knowledgeNeeded\":false}");
		}), mapper);

		List<String> savedReplies = new ArrayList<>();
		var persistence = new AiChatPersistenceService(null, null, null) {
			@Override
			public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
				return List.of();
			}

			@Override
			public void saveTurn(Long userId, Long sessionId, String question, String answer) {
				assertEquals(7L, userId);
				assertEquals(31L, sessionId);
				savedReplies.add(answer);
			}
		};
		var service = new AiChatService(null, null, null, null, null, classifier, persistence, new AiChatMemoryService(persistence, null, null, false),
				List.of(new CartIntentHandler(cart), new CategoryIntentHandler(categories), new PointsMallIntentHandler(pointsMall)));
		var initialize = AiChatService.class.getDeclaredMethod("initIntentHandlers");
		initialize.setAccessible(true);
		initialize.invoke(service);

		String cartAnswer = ask(service, "我的购物车里有什么？");
		assertTrue(cartAnswer.contains("签字笔 · 黑色 × 2"));
		String categoryAnswer = ask(service, "商城有哪些分类？");
		assertTrue(categoryAnswer.contains("办公文具"));
		String pointsAnswer = ask(service, "我换数码券还差多少积分？");
		assertTrue(pointsAnswer.contains("当前有 50 积分"));
		assertTrue(pointsAnswer.contains("数码券 · 需要 80 积分 · 还差 30 积分 · 券已被领完"));
		assertFalse(pointsAnswer.contains("文具券"));
		assertEquals(List.of(cartAnswer, categoryAnswer, pointsAnswer), savedReplies);
	}

	private String ask(AiChatService chat, String question) {
		var chunks = chat.chat(7L, 31L, question, null, null, null).collectList().block(Duration.ofSeconds(5));
		assertEquals(2, chunks.size());
		assertEquals("[DONE]", chunks.getLast());
		return chunks.getFirst();
	}

	private ChatResponse reply(String json) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(json))));
	}

	private <T> T readOnly(Class<T> type, String name, Object expectedArgument, Object data) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
			assertEquals(name, method.getName());
			assertEquals(List.of(expectedArgument), List.of(args));
			return data;
		}));
	}
}
