package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.controller.spring.ai.AiChatController;
import com.nex.nexmart.controller.user.product.CategoryController;
import com.nex.nexmart.model.entity.Address;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.model.entity.User;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiKnowledge;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.vo.product.BrowseHistoryVO;
import com.nex.nexmart.model.vo.product.FavoriteProductVO;
import com.nex.nexmart.service.intf.product.ProductBrowseHistoryService;
import com.nex.nexmart.service.intf.product.ProductFavoriteService;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.service.ai.intent.AiIntentHandler;
import com.nex.nexmart.service.ai.intent.CategoryIntentHandler;
import com.nex.nexmart.service.impl.CategoryServiceImpl;
import com.nex.nexmart.service.impl.AddressServiceImpl;
import com.nex.nexmart.service.intf.ai.history.AiMessageService;
import com.nex.nexmart.service.ai.rag.DashScopeEmbeddingClient;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagChunkRepository;
import com.nex.nexmart.service.ai.rag.RagDocumentLoader;
import com.nex.nexmart.service.ai.rag.RagIndexedChunk;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class AiToolChatRegressionTest {
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final String PRIVATE_ADDRESS = "示例省样本市样本区专属测试街27号";
	private static final String PRIVATE_NAME = "隐私样本人";
	private static final String PRIVATE_PHONE = "13800009999";

	@Test
	void securedMvcNormalCompletionKeepsTheSseProtocolAndSavesOnce() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web(true)) {
			f.finalText = "你好！";
			String body = post(web, "?toolStatus=true", 31L, 7L, "你好");
			assertEquals("你好！", sseAnswer(body));
			assertEquals(1, f.writes.size());
			assertEquals("你好！", history(web).get(1).path("content").asText());
		}
	}

	@Test
	void securedMvcToolCompletionKeepsProgressAndHistory() throws Exception {
		try (var f = new Fixture(List.of(tool("shopping_cart")), false, false, false); var web = f.web(true)) {
			String body = post(web, "?toolStatus=true", 31L, 7L, "帮我看购物车");
			assertTrue(body.contains("event:tool_status"), body);
			assertEquals(2, body.split("event:tool_status", -1).length - 1);
			assertEquals(1, f.writes.size());
			assertEquals(sseAnswer(body), history(web).get(1).path("content").asText());
			assertEquals(List.of("cart:7"), f.lookups);
		}
	}

	@Test
	void securedMvcModelTimeoutAndSaveFailureEmitOneErrorWithoutSavedHistory() throws Exception {
		try (var f = new Fixture(List.of(tool("shopping_cart")), false, true, false); var web = f.web(true)) {
			assertFailureWithoutSave(post(web, "?toolStatus=true", 31L, 7L, "查询后超时"), f);
		}
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web(true)) {
			f.failSave = true;
			assertFailureWithoutSave(post(web, "?toolStatus=true", 31L, 7L, "你好"), f);
			assertEquals(1, f.saveAttempts);
			assertEquals(0, history(web).size());
		}
	}

	@Test
	void securedMvcStillRejectsGuestInvalidTokenAndUserAccessToAdmin() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web(true)) {
			String base = "http://127.0.0.1:" + web.getWebServer().getPort();
			for (String token : List.of("", "Bearer invalid")) {
				var request = HttpRequest.newBuilder(URI.create(base + "/api/ai/chat"))
						.header("Authorization", token).header("Content-Type", "application/json")
						.POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"你好\"}")).build();
				assertEquals(401, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
			}
			var admin = HttpRequest.newBuilder(URI.create(base + "/api/admin/isolated"))
					.header("Authorization", "Bearer isolated-account").GET().build();
			assertEquals(403, HttpClient.newHttpClient().send(admin, HttpResponse.BodyHandlers.ofString()).statusCode());
			assertTrue(f.requests.isEmpty());
			assertTrue(f.writes.isEmpty());
		}
	}

	@Test
	void ordinaryAssistantStillQueriesPointsAfterStandalonePopupRemoval() throws Exception {
		try (var f = new Fixture(List.of(tool("points_balance")), false, false, false); var web = f.web(true)) {
			f.finalText = "你当前有 110 积分。";
			String body = post(web, "?toolStatus=true", 31L, 7L, "查询我的积分余额");
			assertTrue(sseAnswer(body).contains("110"), body);
			assertTrue(f.lastFacts().contains("110"));
			assertEquals(List.of("points:7"), f.lookups);
			assertEquals(1, f.writes.size());
		}
	}

	@Test
	void priceReplyUsesTheVerifiedQuoteWhenModelSkipsTheTool() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web()) {
			f.finalText = "这款耳机券后只要 9.99 元。";
			String body = post(web, "?toolStatus=true", 31L, 7L, "漫步者耳机多少钱？");
			assertEquals(1, f.requests.size());
			assertTrue(f.requests.getFirst().toString().contains("漫步者耳机多少钱"));
			assertFalse(body.contains("9.99"), body);
			assertTrue(body.contains("当前活动价 100.69 元"), body);
			assertFalse(body.contains("tool_status"), body);
			assertEquals(List.of("product:漫步者耳机"), f.lookups);
			assertEquals(1, f.writes.size());
			assertEquals(sseAnswer(body), history(web).get(1).path("content").asText());
		}
	}

	@Test
	void priceToolReceivesTheUserProductAndFinalSseKeepsOnlyItsFacts() throws Exception {
		try (var f = new Fixture(List.of(tool("product", "{\"keyword\":\"耳机\"}")), false, false, false);
		     var web = f.web()) {
			f.finalText = "现在 9.99 元，已经算上券。";
			var body = post(web, "?toolStatus=true", 31L, 7L, "漫步者耳机券后多少钱？");
			assertEquals(2, f.requests.size());
			assertEquals(List.of("product:漫步者耳机"), f.lookups);
			assertTrue(f.lastFacts().contains("标价 111.88 元，当前活动价 100.69 元"));
			assertTrue(body.contains("\"status\":\"running\"") && body.contains("\"status\":\"success\""), body);
			assertTrue(body.contains("券后价以本人可用优惠券及结算预览为准"), body);
			assertFalse(body.contains("9.99"), body);
			assertEquals(1, f.writes.size());
			assertEquals(sseAnswer(body), history(web).get(1).path("content").asText());
		}
	}

	@Test
	void priceToolReturnsEmptyOrUnavailableFactsWithoutInventingAPrice() throws Exception {
		try (var f = new Fixture(List.of(tool("product")), false, false, false); var web = f.web()) {
			f.finalText = "虚构价格 9.99 元。";
			f.productQuote = "商城中未找到相关商品。";
			var missing = post(web, "", 31L, 7L, "没见过的耳机多少钱？");
			assertEquals(f.productQuote, sseAnswer(missing));
			assertFalse(missing.contains("tool_status"), missing);
			f.productQuote = null;
			var failed = post(web, "?toolStatus=true", 31L, 7L, "耳机多少钱？");
			assertTrue(failed.contains("\"status\":\"error\""), failed);
			assertEquals("暂时无法核实商品价格，请稍后查看商品详情。", sseAnswer(failed));
			assertEquals(List.of("product:没见过的耳机", "product:耳机"), f.lookups);
			assertEquals(2, f.writes.size());
		}
	}

	@Test
	void defaultAddressAndCartAreAnsweredInEitherOrder() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web()) {
			f.failModel = true;
			for (String question : List.of("我的默认收货地址是哪里？购物车现在有什么",
					"购物车现在有什么？我的默认收货地址是哪里")) {
				String body = post(web, "", 31L, 7L, question);
				assertTrue(body.contains("你的默认收货地址是：" + PRIVATE_ADDRESS), body);
				assertTrue(body.contains("购物车事实 7"), body);
				assertFalse(body.contains("规则证据"), body);
				assertTrue(body.contains("data:\"[DONE]\""), body);
				assertFalse(body.contains("tool_status"), body);
			}
			assertEquals(List.of("address:7", "cart:7", "address:7", "cart:7"), f.lookups);
			assertTrue(f.requests.isEmpty());
			assertEquals(2, f.writes.size());
			var history = history(web);
			assertEquals(4, history.size());
			for (int index : List.of(1, 3)) {
				String content = history.get(index).path("content").asText();
				assertTrue(content.contains("详细地址仅在本次回复中显示"), content);
				assertTrue(content.contains("购物车事实 7"), content);
				assertFalse(content.contains(PRIVATE_ADDRESS), content);
			}
			f.failModel = false;
			f.ask(7L, 31L, "你好", null);
			String request = f.requests.getFirst().toString();
			assertTrue(request.contains("购物车事实 7"), request);
			for (String sensitive : List.of(PRIVATE_ADDRESS, PRIVATE_NAME, PRIVATE_PHONE)) {
				assertFalse(request.contains(sensitive), request);
			}
		}
	}

	@Test
	void addressAndCartFailuresAreIndependentAndUseTheCorrectOwnerAndAddressSource() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false)) {
			String question = "我的默认收货地址是哪里？购物车现在有什么";
			assertTrue(f.ask(7L, 31L, question, 71L).contains(PRIVATE_ADDRESS));
			assertEquals(List.of("address:7", "cart:7"), f.lookups);

			String otherAccount = f.ask(8L, 31L, question, 71L);
			assertTrue(otherAccount.contains("暂无默认收货地址") && otherAccount.contains("购物车事实 8"), otherAccount);
			assertFalse(otherAccount.contains(PRIVATE_ADDRESS), otherAccount);
			f.addressUnavailable = true;
			String failedAddress = f.ask(7L, 31L, question, null);
			assertTrue(failedAddress.contains("暂时无法查询默认收货地址") && failedAddress.contains("购物车事实 7"), failedAddress);
			f.addressUnavailable = false;
			f.cartUnavailable = true;
			String failedCart = f.ask(7L, 31L, question, null);
			assertTrue(failedCart.contains(PRIVATE_ADDRESS) && failedCart.contains("暂时无法读取购物车"), failedCart);
			f.cartUnavailable = false;

			String orderQuestion = "这单的收货地址是哪里？购物车现在有什么";
			String noOrder = f.ask(7L, 31L, orderQuestion, null);
			assertTrue(noOrder.contains("选择要查询收货地址的订单") && noOrder.contains("购物车事实 7"), noOrder);
			String foreignOrder = f.ask(8L, 31L, orderQuestion, 71L);
			assertTrue(foreignOrder.contains("找不到这笔本人订单") && foreignOrder.contains("购物车事实 8"), foreignOrder);
			String ownedOrder = f.ask(7L, 31L, orderQuestion, 71L);
			assertTrue(ownedOrder.contains("订单快照样本街71号") && ownedOrder.contains("购物车事实 7"), ownedOrder);
			assertFalse(ownedOrder.contains(PRIVATE_ADDRESS), ownedOrder);
			assertTrue(f.lookups.containsAll(List.of("address:8", "cart:8", "order:8:71", "order:7:71")));
			assertTrue(f.ask(7L, 31L, "我的默认收货地址是哪里", null).contains(PRIVATE_ADDRESS));
			assertTrue(f.requests.isEmpty(), "地址分支不应访问模型");
			assertEquals(8, f.writes.size());
		}
	}

	@Test
	void categoryListIsVerifiedEvenWhenTheModelWouldInventIt() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web()) {
			f.finalText = "商城公开分类共 8 个：编造分类。";
			String body = post(web, "?toolStatus=true", 31L, 7L, "商城当前有哪些商品分类？");
			assertEquals(List.of("category:" + UserRoleConstants.ROLE_USER), f.lookups,
					() -> "模型请求数：" + f.requests.size());
			var userCategories = new CategoryController(f.categories).list(null).getData();
			assertTrue(body.contains("共 " + userCategories.size() + " 个"), body);
			assertTrue(body.contains(String.join("、", userCategories.stream().map(Category::getName).toList())), body);
			assertFalse(body.contains("编造分类"), body);
			assertFalse(body.contains("tool_status"), body);
			assertTrue(f.requests.isEmpty());
			assertEquals(1, f.writes.size());
			assertEquals(sseAnswer(body), history(web).get(1).path("content").asText());
		}
	}

	@Test
	void categoryEmptyAndFailureStillAnswerCartWithoutChangingToolEvents() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web()) {
			f.categoryNames = List.of();
			String body = post(web, "?toolStatus=true", 31L, 7L, "商城有哪些分类？");
			assertTrue(body.contains("暂无可浏览的商品分类"), body);
			f.categoryNames = null;
			body = post(web, "?toolStatus=true", 31L, 7L, "我的购物车里有什么？商城有哪些分类？");
			assertTrue(body.contains("暂时无法读取商城分类"), body);
			assertTrue(body.contains("购物车事实 7"), body);
			assertFalse(body.contains("tool_status"), body);
			assertEquals(List.of("category:0", "cart:7", "category:0"), f.lookups);
			assertTrue(f.requests.isEmpty());
			assertEquals(2, f.writes.size());
			assertEquals(sseAnswer(body), history(web).get(3).path("content").asText());
		}
	}

	@Test
	void categoryMixedWithAnotherQuestionKeepsOnlyVerifiedFactsAndRealToolStatus() throws Exception {
		for (var tools : List.of(List.<Tool>of(), List.of(tool("order_stats", "{\"mode\":\"separate\",\"statuses\":[2,3]}")))) {
			try (var f = new Fixture(tools, false, false, false); var web = f.web()) {
				f.finalText = "公开分类有 8 个：编造分类。";
				String body = post(web, "?toolStatus=true", 31L, 7L, "商城现在有几个商品分类？待发货和待收货分别有几笔？");
				assertTrue(body.contains("共 2 个") && body.contains("替身分类甲、替身分类乙"), body);
				assertFalse(body.contains("编造分类"), body);
				String actualRequest = f.requests.getFirst().toString();
				assertTrue(actualRequest.contains("待发货和待收货分别有几笔"), actualRequest);
				assertFalse(actualRequest.contains("商城现在有几个商品分类"), actualRequest);
				assertFalse(actualRequest.contains("\"name\":\"categories\""), actualRequest);
				if (tools.isEmpty()) {
					assertTrue(body.contains("其余问题暂时无法核实"), body);
					assertFalse(body.contains("tool_status"), body);
					assertEquals(1, f.requests.size());
				} else {
					assertTrue(body.contains("合计 12 笔"), body);
					assertTrue(body.contains("\"status\":\"running\"") && body.contains("\"status\":\"success\""), body);
					assertTrue(f.lookups.contains("separate:7:[2, 3]"));
					assertEquals(2, f.requests.size());
				}
				assertEquals(1, f.writes.size());
				assertEquals(sseAnswer(body), history(web).get(1).path("content").asText());
			}
		}
	}

	@Test
	void categoryMixedWithUnavailableModelStillSavesTheVerifiedCategoriesOnce() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web()) {
			f.failModel = true;
			String body = post(web, "", 31L, 7L, "商城现在有哪些分类？退款多久到账？");
			assertTrue(body.contains("共 2 个") && body.contains("替身分类甲、替身分类乙"), body);
			assertTrue(body.contains("其余问题暂时无法核实"), body);
			assertEquals(List.of("category:0"), f.lookups);
			assertEquals(1, f.requests.size());
			assertEquals(1, f.writes.size());
			assertEquals(sseAnswer(body), history(web).get(1).path("content").asText());
		}
	}

	@Test
	void toolPreambleCannotReachEitherSseContractOrSavedAnswer() throws Exception {
		var chunk = new RagChunk("refund", "退货与退款", "test.md", 0, "订单完成后可以申请退货退款。");
		var rag = AiKnowledgeRetrievalTest.retrieval(true,
				List.of(new RagIndexedChunk(chunk, List.of(0.0, 1.0), "fake", "test")), query -> List.of(1.0, 0.0));
		try (var f = new Fixture(List.of(tool("shop_rules")), false, false, false, rag, new AiKnowledgeService(null));
		     var web = f.web()) {
			f.toolPreamble = "商城承诺";
			f.toolPreambleTail = "一小时内到账";
			f.toolCallText = "马上到账";
			f.finalText = "暂未查到相关规定。";
			for (String mode : List.of("?toolStatus=true", "")) {
				String body = post(web, mode, 31L, 7L, "退款多久到账？");
				var frames = List.of(body.split("\n\n"));
				var textFrames = frames.stream().filter(frame -> frame.startsWith("data:")).toList();
				assertEquals(List.of("data:\"暂未查到相关规定。\"", "data:\"[DONE]\""), textFrames, body);
				assertEquals(mode.isEmpty() ? 0 : 2, frames.size() - textFrames.size());
				if (!mode.isEmpty()) {
					assertEquals("running", event(frames.get(0)).path("status").asText());
					assertEquals("success", event(frames.get(1)).path("status").asText());
					assertEquals(event(frames.get(0)).path("callId"), event(frames.get(1)).path("callId"));
				}
				assertEquals("7/31/暂未查到相关规定。", f.writes.getLast());
				String messages = f.requests.getLast().path("messages").toString();
				for (String unverified : List.of(f.toolPreamble, f.toolPreambleTail, f.toolCallText)) {
					assertFalse(messages.contains(unverified), messages);
				}
				assertTrue(messages.contains("provider_0_0"), messages);
			}
			assertEquals(2, f.writes.size());
			assertEquals(4, f.requests.size());
			var history = new AiChatPersistenceService(null, null, null) {
				@Override public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
					var question = new AiMessage();
					question.setRole(1);
					question.setContent("退款多久到账？");
					var answer = new AiMessage();
					answer.setRole(2);
					answer.setContent(f.writes.getLast().split("/", 3)[2]);
					return List.of(question, answer);
				}
			};
			var echo = ChatClient.create(prompt -> new ChatResponse(List.of(
					new Generation(new AssistantMessage(prompt.getUserMessage().getText())))));
			var handoff = new AiHandoffService(history, null, null, echo, JSON).prepare(7L, 31L, null, null);
			assertTrue(handoff.content().contains("暂未查到相关规定。"));
			assertFalse(handoff.content().contains("商城承诺"));
			assertFalse(handoff.content().contains("一小时内到账"));
			assertFalse(handoff.content().contains("马上到账"));
		}
	}

	@Test
	void bothRuleEntrancesSendOnlyTheRedactedTopicToTheEmbeddingEndpoint() throws Exception {
		var inputs = new CopyOnWriteArrayList<String>();
		var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/embeddings", exchange -> {
			try (exchange) {
				inputs.add(JSON.readTree(exchange.getRequestBody()).path("input").get(0).asText());
				var payload = JSON.createObjectNode();
				var vector = payload.putArray("data").addObject().put("index", 0).putArray("embedding");
				for (int i = 0; i < DashScopeEmbeddingClient.DIMENSIONS; i++) vector.add(i == 0 ? 1 : 0);
				var bytes = JSON.writeValueAsBytes(payload);
				exchange.getResponseHeaders().set("Content-Type", "application/json");
				exchange.sendResponseHeaders(200, bytes.length);
				exchange.getResponseBody().write(bytes);
			}
		});
		server.start();
		try {
			var embeddings = new DashScopeEmbeddingClient(org.springframework.web.client.RestClient.builder(),
					"local-test-only", "http://127.0.0.1:" + server.getAddress().getPort(), "fake");
			var vector = java.util.stream.IntStream.range(0, DashScopeEmbeddingClient.DIMENSIONS)
					.mapToObj(i -> i == 1 ? 1.0 : 0.0).toList();
			var chunk = new RagChunk("refund", "退货与退款", "test.md", 0, "订单完成后可以申请退货退款。");
			var repository = new RagChunkRepository(null, null) {
				@Override public List<RagIndexedChunk> findByModel(String model) {
					return List.of(new RagIndexedChunk(chunk, vector, model, "test"));
				}
			};
			String sensitive = "收件人张三，手机 138-0013-8000，退款多久到账？";
			var rag = new RagRetrievalService(repository, embeddings);
			try (var f = new Fixture(List.of(tool("shop_rules")), false, false, false, rag, new AiKnowledgeService(null))) {
				f.ask(7L, 31L, sensitive, null);
				f.failModel = true;
				f.ask(7L, 31L, sensitive, null);
				f.failModel = false;
				f.ask(7L, 31L, "收件人张三，手机 138 0013 8000", null);
				f.ask(7L, 31L, "手机可以退货吗", null);
			}
			assertEquals(List.of("退款多久到账？", "退款多久到账？", "手机可以退货吗"), inputs);
		} finally {
			server.stop(0);
		}
	}

	@Test
	void mvcEmitsNamedEventsWithSingleJsonObjectAndKeepsOldSseProtocol() throws Exception {
		try (var fixture = new Fixture(List.of(tool("shopping_cart"), tool("owned_coupons")), false, false, false);
			 var web = fixture.web()) {
			String optedIn = post(web, "?toolStatus=true", 31L, 7L, "购物车和券一起查");
			List<String> frames = List.of(optedIn.split("\r?\n\r?\n"));
			assertEquals(4, frames.stream().filter(f -> f.startsWith("event:")).count(), optedIn);
			JsonNode running = event(frames.get(0));
			JsonNode success = event(frames.get(1));
			assertEquals("查询购物车", running.path("label").asText());
			assertEquals("running", running.path("status").asText());
			assertEquals("success", success.path("status").asText());
			assertEquals(running.path("callId"), success.path("callId"));
			assertNotEquals(running.path("callId"), event(frames.get(2)).path("callId"));
			assertEquals("error", event(frames.get(3)).path("status").asText());
			assertTrue(optedIn.contains("data:\"核实正文 \\n第二行\""), optedIn);
			assertFalse(optedIn.contains("[1]"), optedIn);
			assertTrue(optedIn.endsWith("data:\"[DONE]\"\n\n"), optedIn);
			assertEquals(List.of("cart:7", "coupon:7"), fixture.lookups);
			assertEquals(1, fixture.writes.size());
			assertFalse(fixture.writes.getFirst().contains("tool_status"));
			assertTrue(fixture.lastFacts().contains("购物车事实 7"));
			assertTrue(fixture.lastFacts().contains("暂时失败"));
			assertEquals(2, fixture.requests.size());
			var definitions = fixture.requests.getFirst().path("tools");
			assertEquals(16, definitions.size());
			assertTrue(definitions.toString().contains("\"name\":\"favorites\""), definitions.toString());
			assertTrue(definitions.toString().contains("\"name\":\"browse_history\""), definitions.toString());
			assertFalse(definitions.toString().contains("userId"));
			assertFalse(fixture.requests.getFirst().path("messages").toString().contains("tool_status"));
			assertFalse(optedIn.contains("此失败内容"));

			String legacy = post(web, "", 32L, 8L, "购物车和券一起查");
			assertFalse(legacy.contains("event:"), legacy);
			assertTrue(legacy.endsWith("data:\"[DONE]\"\n\n"), legacy);
			assertEquals(List.of("cart:7", "coupon:7", "cart:8", "coupon:8"), fixture.lookups);
			assertEquals(2, fixture.writes.size());
			assertTrue(fixture.writes.getLast().startsWith("8/32/"));
			assertFalse(fixture.requests.getLast().path("messages").toString().contains("历史来自会话31"));
		}
	}

	@Test
	void personalRecordToolsQueryOnlyTheCurrentAccountWithKeywordAndDateRange() throws Exception {
		try (var f = new Fixture(List.of(
				tool("favorites", "{\"keyword\":\"耳机\"}"),
				tool("browse_history", "{\"fromDate\":\"2026-12-23\",\"throughDate\":\"2026-12-23\"}")), false, false, false)) {
			var favorite = new FavoriteProductVO();
			favorite.setProductId(11L);
			favorite.setName("降噪耳机");
			favorite.setPrice(new java.math.BigDecimal("299.00"));
			favorite.setDiscountedPrice(new java.math.BigDecimal("259.50"));
			favorite.setStock(8);
			favorite.setCreatedAt(java.time.LocalDateTime.of(2026, 12, 22, 9, 5));
			f.favoriteRecords = List.of(favorite);
			f.favoriteTotal = 3;
			var viewed = new BrowseHistoryVO();
			viewed.setProductId(12L);
			viewed.setName("蓝牙耳机");
			viewed.setPrice(new java.math.BigDecimal("199.00"));
			viewed.setViewedAt(java.time.LocalDateTime.of(2026, 12, 23, 21, 30));
			f.browseHistoryRecords = List.of(viewed);
			f.browseHistoryTotal = 1;

			f.ask(7L, 31L, "我的收藏里有哪些耳机？昨天看过什么？", null);

			assertEquals(List.of("favorites:7:耳机:null:null", "history:7:null:2026-12-23T00:00:2026-12-24T00:00"),
					f.lookups);
			String facts = f.lastFacts();
			assertTrue(facts.contains("符合条件的收藏商品共 3 件，以下列出最近收藏的 1 件："), facts);
			assertTrue(facts.contains("- 降噪耳机，标价 299 元，当前活动价 259.5 元，库存 8 件，收藏于 2026-12-22 09:05"), facts);
			assertTrue(facts.contains("其余收藏可在「我的收藏」页面查看。"), facts);
			assertTrue(facts.contains("蓝牙耳机，标价 199 元，最后浏览于 2026-12-23 21:30"), facts);
		}
	}

	@Test
	void mixedRefundQuestionChecksOwnedOrderAndKeepsKnowledgeReference() throws Exception {
		try (var f = new Fixture(List.of(tool("shop_rules", "{\"topic\":\"退款到账\"}"), tool("refund_eligibility")), false, false, false)) {
			f.toolPreamble = "尚未查询的前导语";
			String reply = f.ask(7L, 31L, "退款多久到账，这单还能退吗", 71L);
			assertTrue(reply.contains("参考来源：[1] 退款规则"));
			assertFalse(reply.contains(f.toolPreamble));
			assertEquals(List.of("rules:退款到账", "order:7:71", "eligibility:7:71"), f.lookups);
			assertTrue(f.lastFacts().contains("规则证据"));
			assertTrue(f.lastFacts().contains("本人订单可申请售后"));
		}
		try (var f = new Fixture(List.of(tool("shop_rules")), false, false, false)) {
			f.ask(7L, 31L, "怎么查退款进度", 71L);
			assertEquals(List.of("rules:怎么查退款进度"), f.lookups);
		}
		try (var f = new Fixture(List.of(tool("refund_progress")), false, false, false)) {
			f.ask(7L, 31L, "帮我查一下我的退款进度", null);
			assertEquals(List.of("refunds:7"), f.lookups);
		}
	}

	@Test
	void healthyLowScoreBlocksGenericKeywordFallbackInBothChatPaths() throws Exception {
		var embeddings = new DashScopeEmbeddingClient(org.springframework.web.client.RestClient.builder(),
				"local-test-only", "http://127.0.0.1", "fake") {
			@Override public List<Double> embedQuery(String query) { return List.of(1.0, 0.0); }
		};
		var repository = new RagChunkRepository(null, null) {
			@Override public List<RagIndexedChunk> findByModel(String model) {
				return List.of(new RagIndexedChunk(new RagChunk("refund", "退款售后", "test.md", 0,
						"订单完成后七天内可以申请退货退款。"), List.of(0.0, 1.0), model, "test"));
			}
		};
		var rag = new RagRetrievalService(repository, embeddings);
		var threshold = RagRetrievalService.class.getDeclaredField("minScore");
		threshold.setAccessible(true);
		threshold.setDouble(rag, 0.45);
		var generic = new AiKnowledge();
		generic.setTitle("旧退款资料");
		generic.setContent("订单完成后七天内可申请退款。");
		generic.setTags("退款,订单");
		var mapper = (com.nex.nexmart.mapper.base.AiKnowledgeMapper) Proxy.newProxyInstance(
				getClass().getClassLoader(), new Class<?>[]{com.nex.nexmart.mapper.base.AiKnowledgeMapper.class},
				(proxy, method, args) -> List.of(generic));
		assertAll(List.of(false, true).stream().map(local -> () -> {
			try (var fixture = new Fixture(List.of(tool("shop_rules")), false, false, false, rag, new AiKnowledgeService(mapper))) {
				fixture.failModel = local;
				fixture.finalText = "退款需要三个工作日 [1]";
				String answer = fixture.ask(7L, 31L, "退款多久到账？", null);
				String evidence = local ? answer : fixture.lastFacts();
				assertFalse(evidence.contains("旧退款资料"), evidence);
				assertTrue(evidence.contains("暂未查到相关规定"), evidence);
				assertTrue(answer.contains("暂未查到相关规定"), answer);
				assertFalse(answer.contains("三个工作日"), answer);
				assertFalse(answer.contains("参考来源"), answer);
				assertTrue(answer.endsWith("[DONE]"), answer);
				assertEquals(1, fixture.writes.size());
			}
		}));
	}

	@Test
	void mixedNoEvidenceKeepsOwnedEligibilityAndSanitizesBothRetrievalPaths() throws Exception {
		String topic = "退款多久到账，订单号 NX20260001，收货地址：测试市演示路88号，电话13800138000，退款#12";
		String question = "退款多久到账，这单还能退吗，订单号 NX20260001，地址：测试市演示路88号，电话13800138000，退款#12";
		// 本轮纯规则检索参数含有私人信息，订单归属仍使用原始问题独立核验。
		var topicArg = JSON.createObjectNode().put("topic", topic).toString();
		for (boolean local : List.of(false, true)) {
			var sentToVector = new CopyOnWriteArrayList<String>();
			var refund = new RagChunk("refund", "退货与退款", "test.md", 0, "订单完成后可申请退款。");
			var rag = AiKnowledgeRetrievalTest.retrieval(true,
					List.of(new RagIndexedChunk(refund, List.of(0.0, 1.0), "fake", "test")), query -> {
						sentToVector.add(query);
						return List.of(1.0, 0.0);
					});
			try (var fixture = new Fixture(List.of(tool("shop_rules", topicArg), tool("refund_eligibility")),
					false, false, false, rag, new AiKnowledgeService(AiKnowledgeRetrievalTest.mapper(
							ignored -> fail("正常低分不能读关键词库"))))) {
				fixture.failModel = local;
				fixture.toolPreamble = "未经核实的说明";
				fixture.finalText = "预计三天到账 [99]";
				// 不附带退款编号的变体用于本地路径，避免被解释为指定退款记录。
				String answer = fixture.ask(7L, 31L, local ? question.replace("，退款#12", "") : question, 71L);
				assertTrue(answer.contains("本人订单可申请售后"), answer);
				assertTrue(answer.contains("暂未查到相关规定"), answer);
				assertFalse(answer.contains("三天到账"), answer);
				assertFalse(answer.contains(fixture.toolPreamble), answer);
				assertFalse(answer.contains("参考来源"), answer);
				assertTrue(answer.endsWith("[DONE]"), answer);
				assertEquals(1, fixture.writes.size());
				assertEquals(List.of("orderNo:7:NX20260001", "eligibility:7:73"),
						fixture.lookups.stream().filter(item -> !item.startsWith("detail:")).toList());
				assertEquals(1, sentToVector.size());
				String input = sentToVector.getFirst();
				assertTrue(input.contains("退款多久到账"), input);
				for (String privateText : List.of("NX20260001", "演示路88号", "13800138000", "#12")) {
					assertFalse(input.contains(privateText), input);
				}
				if (!local) {
					assertTrue(fixture.lastFacts().contains("本人订单可申请售后"));
					assertTrue(fixture.lastFacts().contains("暂未查到相关规定"));
				}
			}
		}
	}

	@Test
	void topicalEvidenceDoesNotSupplyAnUnwrittenWarrantyCommitment() throws Exception {
		var chunk = new RagDocumentLoader().load().stream()
				.filter(rule -> "商品与评价".equals(rule.title())).findFirst().orElseThrow();
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int limit) {
				assertEquals("商品保修期限", query);
				return RagSearchResult.fromHits(List.of(new RagHit(chunk, 0.9)));
			}
		};
		try (var fixture = new Fixture(List.of(tool("shop_rules", "{\"topic\":\"商品保修期限\"}")),
				false, false, false, rag, new AiKnowledgeService(null))) {
			fixture.finalText = "暂未查到相关规定。[99]";
			String answer = fixture.ask(7L, 31L, "普通商品有没有两年保修期", null);
			assertEquals("暂未查到相关规定。[DONE]", answer);
			assertTrue(fixture.lastFacts().contains("商品与评价"));
			assertFalse(fixture.lastFacts().contains("保修"));
			assertTrue(fixture.requests.getLast().path("messages").get(0).path("content").asText().contains("保修承诺"));
			assertFalse(fixture.writes.getFirst().contains("参考来源"));
		}
	}

	@Test
	void ordinaryGreetingsDoNotRequireRulesOrReferences() throws Exception {
		assertFalse(AiIntentClassifier.classifyOffline("你好！").getKnowledgeNeeded());
		try (var fixture = new Fixture(List.of(), false, false, false); var web = fixture.web()) {
			fixture.finalText = "你好！";
			fixture.finalTextTail = "有什么可以帮你？";
			String body = post(web, "", 31L, 7L, "你好！");
			assertEquals(List.of("data:\"你好！\"", "data:\"有什么可以帮你？\"", "data:\"[DONE]\""),
					List.of(body.split("\n\n")));
			assertTrue(fixture.lookups.isEmpty());
			assertEquals(1, fixture.requests.size());
			assertEquals(List.of("7/31/你好！有什么可以帮你？"), fixture.writes);
		}
	}

	@Test
	void repeatedRuleResultsKeepStableNumbersAndVerifiedFailureFacts() throws Exception {
		var refund = new RagHit(new RagChunk("refund", "退货与退款", "test.md", 0, "订单售后页面提供退款状态。"), 0.9);
		var help = new RagHit(new RagChunk("help", "人工客服", "test.md", 0, "请到客服中心。"), 0.9);
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int limit) {
				return RagSearchResult.fromHits(query.contains("客服") ? List.of(refund, help) : List.of(refund, refund));
			}
		};
		var plan = List.of(tool("shop_rules", "{\"topic\":\"如何查看退款进度\"}"),
				tool("shop_rules", "{\"topic\":\"人工客服\"}"), tool("shopping_cart"));
		try (var fixture = new Fixture(plan, false, false, false, rag, new AiKnowledgeService(null))) {
			fixture.finalText = "请到客服中心 [2] [2] [99]。";
			String answered = fixture.ask(7L, 31L, "如何查看退款进度，客服在哪，购物车也帮我查一下", null);
			assertTrue(answered.contains("参考来源：[2] 人工客服"), answered);
			assertFalse(answered.contains("[99]"), answered);
			assertFalse(answered.contains("[1] 退货与退款"), answered);
			assertEquals(2, fixture.lastFacts().split("\\[1] 退货与退款", -1).length - 1);
			assertTrue(fixture.lastFacts().contains("[2] 人工客服"));
			assertEquals(1, fixture.writes.size());

			fixture.failAfterTools = true;
			String failed = fixture.ask(7L, 32L, "如何查看退款进度，客服在哪，购物车也帮我查一下", null);
			assertTrue(failed.endsWith("[ERROR]"), failed);
			assertTrue(failed.contains("购物车事实 7"), failed);
			assertEquals(1, failed.split("订单售后页面提供退款状态", -1).length - 1);
			assertTrue(failed.contains("参考来源：[1] 退货与退款；[2] 人工客服"), failed);
			assertEquals(1, fixture.writes.size());
		}
	}

	@Test
	void orderDetailsAndAllOwnedCountsCanRunTogetherWithoutGuessingOrder() throws Exception {
		var stats = tool("order_stats", "{\"mode\":\"separate\",\"statuses\":[2,3]}");
		try (var f = new Fixture(List.of(tool("order_detail"), stats), false, false, false)) {
			f.ask(7L, 31L, "订单号 NX20260001 的详情，还有我的待发货、待收货分别几笔，合计多少？", 71L);
			assertEquals(List.of("orderNo:7:NX20260001", "detail:73", "separate:7:[2, 3]"), f.lookups);
			assertTrue(f.lastFacts().contains("合计 12 笔"));
			assertEquals(List.of("7/31/ORDER/73"), f.associations);
		}
		try (var f = new Fixture(List.of(tool("order_detail")), false, false, false)) {
			f.ask(7L, 31L, "帮我查这单", null);
			assertTrue(f.lookups.isEmpty());
			assertTrue(f.lastFacts().contains("请先从我的订单选择"));
			f.ask(7L, 31L, "帮我查这单", 99L);
			assertEquals(List.of("order:7:99"), f.lookups);
			assertTrue(f.lastFacts().contains("找不到该本人订单"));
		}
	}

	@Test
	void aiSearchBudgetHelpUsesRetrievedRuleDirectlyWithCitation() throws Exception {
		String rule = "点击「继续筛选」可沿用已有条件。例如先搜「300 元以内的电饭煲」，再说「预算再降 50」，"
				+ "目标上限为 250 元。想去掉价格限制可说「取消预算」。想清空全部旧条件，请点击「开始新搜索」。";
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int topK) {
				return RagSearchResult.fromHits(List.of(new RagHit(new RagChunk("ai_search",
						"AI 搜索与继续筛选", "test.md", 0, rule), 0.95)));
			}
		};
		try (var f = new Fixture(List.of(), false, false, false, rag, null)) {
			f.finalText = "不应交给模型自由发挥";
			String answer = f.ask(7L, 31L, "AI 搜索怎么清掉之前的预算？", null);

			assertTrue(f.requests.isEmpty(), "规则帮助应直接交付已检索到的规则，不交给模型猜测");
			assertTrue(answer.contains("取消预算"), answer);
			assertTrue(answer.contains("保留其他条件"), answer);
			assertTrue(answer.contains("开始新搜索"), answer);
			assertTrue(answer.contains("清空全部筛选"), answer);
			assertTrue(answer.contains("参考来源：[1] AI 搜索与继续筛选"), answer);
			assertFalse(answer.contains("清空搜索记录"), answer);
			assertEquals(1, f.writes.size());
			assertEquals(answer.replace("[DONE]", ""), f.writes.getFirst().split("/", 3)[2]);
		}
	}

	@Test
	void aiSearchBudgetHelpCitesOnlyMatchedRuleWhenOtherHitsComeFirst() throws Exception {
		String rule = "点击「继续筛选」可沿用已有条件。想去掉价格限制可说「取消预算」。想清空全部旧条件，请点击「开始新搜索」。";
		var other = new RagHit(new RagChunk("other", "促销活动", "test.md", 0, "其他规则。"), 0.99);
		var matched = new RagHit(new RagChunk("ai_search", "AI 搜索与继续筛选", "test.md", 0, rule), 0.95);
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int topK) {
				return RagSearchResult.fromHits(List.of(other, matched));
			}
		};
		try (var f = new Fixture(List.of(), false, false, false, rag, null)) {
			f.finalText = "不应交给模型自由发挥";
			String answer = f.ask(7L, 31L, "AI 搜索怎么清掉之前的预算？", null);

			assertTrue(f.requests.isEmpty(), answer);
			assertTrue(answer.contains("开始新搜索」。[1]"), answer);
			assertTrue(answer.contains("参考来源：[1] AI 搜索与继续筛选"), answer);
			assertFalse(answer.contains("[2]"), answer);
			assertFalse(answer.contains("促销活动"), answer);
		}
	}

	@Test
	void mixedAiSearchBudgetHelpDoesNotSwallowOtherShoppingRequest() throws Exception {
		String rule = "想去掉价格限制可说「取消预算」。想清空全部旧条件，请点击「开始新搜索」。";
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int topK) {
				return RagSearchResult.fromHits(List.of(new RagHit(new RagChunk("ai_search",
						"AI 搜索与继续筛选", "test.md", 0, rule), 0.95)));
			}
		};
		try (var f = new Fixture(List.of(), false, false, false, rag, null)) {
			f.finalText = "取消预算可保留其他条件，同时为你推荐手机。";
			String answer = f.ask(7L, 31L, "AI 搜索怎么清掉之前的预算，顺便推荐一款手机", null);

			assertEquals(1, f.requests.size(), answer);
			assertEquals("取消预算可保留其他条件，同时为你推荐手机。[DONE]", answer);
			assertFalse(answer.contains("开始新搜索。[1]"), answer);
		}
	}

	@Test
	void aiSearchBudgetHelpFallsBackWhenRetrievalThrows() throws Exception {
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int topK) {
				throw new IllegalStateException("retrieval failed");
			}
		};
		try (var f = new Fixture(List.of(), false, false, false, rag, null)) {
			f.finalText = "暂未查到相关规定。";
			String answer = f.ask(7L, 31L, "AI 搜索怎么清掉之前的预算？", null);

			assertEquals(1, f.requests.size(), answer);
			assertEquals("暂未查到相关规定。[DONE]", answer);
			assertFalse(answer.contains("取消预算"), answer);
		}
	}

	@Test
	void aiSearchBudgetHelpFallsBackWhenRuleEvidenceIsNotRelevant() throws Exception {
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int topK) {
				return RagSearchResult.fromHits(List.of());
			}
		};
		try (var f = new Fixture(List.of(), false, false, false, rag, null)) {
			f.finalText = "暂未查到相关规定。";
			String answer = f.ask(7L, 31L, "AI 搜索怎么清掉之前的预算？", null);

			assertEquals(1, f.requests.size(), "低相关时仍交给原模型与拒答链路");
			assertEquals("暂未查到相关规定。[DONE]", answer);
			assertFalse(answer.contains("取消预算"), answer);
		}
	}

	@Test
	void budgetHelpRouteDoesNotStealOperationsOrOtherRuleQuestions() throws Exception {
		var rag = new RagRetrievalService(null, null) {
			@Override public RagSearchResult searchForAnswer(String query, int topK) {
				return RagSearchResult.fromHits(List.of(new RagHit(new RagChunk("ai_search",
						"AI 搜索与继续筛选", "test.md", 0, "想去掉价格限制可说「取消预算」。"), 0.95)));
			}
		};
		try (var f = new Fixture(List.of(), false, false, false, rag, null)) {
			for (String question : List.of("如何删除对话记录", "只取消价格限制", "促销商品能否用订单券", "取消预算")) {
				f.finalText = "模型回复：" + question;
				String answer = f.ask(7L, 31L, question, null);
				assertEquals("模型回复：" + question + "[DONE]", answer, question);
				assertTrue(f.lookups.stream().noneMatch(item -> item.startsWith("rules:")), question);
			}
			assertEquals(4, f.requests.size());
		}
	}

	@Test
	void attachedProductFactsAreInjectedIntoModelPromptAndSwitchFollowsSessionContext() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false)) {
			f.productContexts.put(11L, "【当前咨询商品】\n商品名称：乐事薯片60g\n标价：7.50 元\n"
					+ "适用促销：暂无适用于当前商品的进行中促销活动。");
			f.productContexts.put(12L, "【当前咨询商品】\n商品名称：薯愿原味薯片\n标价：6.00 元\n"
					+ "适用促销：测试满减（满 20 元减 3 元，有效期至 2026-12-31 23:59）。");
			f.finalText = "以下只回答当前咨询商品。";

			f.askProduct(7L, 31L, "这件商品现在多少钱？有哪些规格可选？", 11L);
			String firstSystem = f.requests.getFirst().path("messages").get(0).path("content").asText();
			String firstCurrent = lastMessage(f.requests.getFirst());
			assertTrue(firstCurrent.contains("乐事薯片60g"), firstCurrent);
			assertTrue(firstCurrent.contains("适用促销：暂无适用于当前商品的进行中促销活动"), firstCurrent);
			assertTrue(firstSystem.contains("历史消息或其他资料中出现的商品不能覆盖当前咨询对象"), firstSystem);
			assertTrue(firstSystem.contains("若本轮明确点名其他商品或要求对比"), firstSystem);
			assertTrue(firstSystem.contains("不得用其他商品代替"), firstSystem);

			f.askProduct(7L, 31L, "换成这件，现在有什么优惠？", 12L);
			String secondCurrent = lastMessage(f.requests.get(1));
			assertTrue(secondCurrent.contains("薯愿原味薯片"), secondCurrent);
			assertTrue(secondCurrent.contains("测试满减"), secondCurrent);
			assertFalse(secondCurrent.contains("乐事薯片60g"), secondCurrent);
			assertEquals(List.of("currentProduct:11", "currentProduct:12"),
					f.lookups.stream().filter(item -> item.startsWith("currentProduct:")).toList());
		}
	}

	@Test
	void explicitOrderQuestionDropsAttachedProductContext() throws Exception {
		try (var f = new Fixture(List.of(tool("order_detail")), false, false, false)) {
			f.productContexts.put(11L, "【当前咨询商品】\n商品名称：不应注入的当前商品");
			f.orderDetailsText = "【当前咨询订单】\n订单号：NX20260001\n订单状态：待发货\n"
					+ "下一步可做：等待商家处理发货，可在「我的订单」查看详情。";
			f.finalText = "这笔订单待发货。";
			String answer = String.join("", f.service.chatEvents(7L, 31L,
							"订单号 NX20260001 现在是什么状态？", 11L, null, null, true)
					.filter(event -> event.text() != null).map(AiChatService.ChatEvent::text)
					.collectList().block(Duration.ofSeconds(8)));

			assertTrue(answer.contains("待发货"), answer);
			String current = lastMessage(f.requests.getFirst());
			assertTrue(current.contains("本轮有待核验的指定订单"), current);
			assertFalse(current.contains("不应注入的当前商品"), current);
			assertEquals(List.of("orderNo:7:NX20260001", "detail:73"),
					f.lookups.stream().filter(item -> !item.startsWith("rules:")).toList());
			String system = f.requests.getFirst().path("messages").get(0).path("content").asText();
			assertTrue(system.contains("不把当前咨询商品当作该订单商品"), system);
		}
	}

	@Test
	void unavailableAttachedProductStillGetsSafeFallbackContext() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false)) {
			f.finalText = "商品资料暂时无法核实，请返回商品详情页查看。";
			String answer = f.askProduct(7L, 31L, "有什么口味？", 99L);

			assertEquals(1, f.requests.size());
			String current = lastMessage(f.requests.getFirst());
			assertTrue(current.contains("商品资料暂时无法核实"), current);
			assertTrue(answer.contains("暂时无法核实"), answer);
		}
	}

	@Test
	void systemPromptUsesActualNavigationNameForCustomerService() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false)) {
			f.ask(7L, 31L, "你好", null);
			String system = f.requests.getFirst().path("messages").get(0).path("content").asText();
			assertTrue(system.contains("导航栏「人工客服」"), system);
			assertFalse(system.contains("客服中心"), system);
		}
	}

	@Test
	void orderDetailGuidanceRequiresVerifiedStatusAndNextStep() throws Exception {
		try (var f = new Fixture(List.of(tool("order_detail")), false, false, false)) {
			f.orderDetailsText = "【当前咨询订单】\n订单状态：待发货\n"
					+ "下一步可做：等待商家处理发货，可在「我的订单」查看发货进度。";
			f.ask(7L, 31L, "订单号 NX20260001 现在是什么状态？接下来可以做什么？", 71L);

			String system = f.requests.getFirst().path("messages").get(0).path("content").asText();
			assertTrue(system.contains("订单详情中的「下一步可做」"), system);
			assertTrue(f.lastFacts().contains("下一步可做：等待商家处理发货"), f.lastFacts());
		}
	}

	private static String lastMessage(JsonNode request) {
		var messages = request.path("messages");
		return messages.get(messages.size() - 1).path("content").asText();
	}

	@Test
	void noToolRequestProducesNoProgressAndSimpleCountLimitRemainsDeterministic() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false)) {
			var events = f.events(7L, 31L, "你好", null).collectList().block(Duration.ofSeconds(8));
			assertTrue(events.stream().allMatch(e -> e.toolStatus() == null));
			assertEquals("[DONE]", events.getLast().text());
			assertTrue(f.lookups.isEmpty());
			assertEquals(1, f.requests.size());
			assertTrue(f.ask(7L, 31L, "我有多少订单还没收到退款", null).contains("暂时无法准确统计"));
			assertEquals(1, f.requests.size());
		}
	}

	@Test
	void repeatedToolsReuseResultAndLoopBudgetPreventsUnboundedRequests() throws Exception {
		try (var f = new Fixture(List.of(tool("shopping_cart"), tool("shopping_cart", "{ \"userId\": 99 }"),
				tool("shopping_cart")), false, false, true)) {
			var events = f.events(7L, 31L, "连续尝试查购物车", null).collectList().block(Duration.ofSeconds(8));
			assertEquals(List.of("cart:7"), f.lookups);
			assertEquals(3, f.requests.size());
			assertEquals(2, events.stream().filter(e -> e.toolStatus() != null).count());
			assertTrue(events.stream().anyMatch(e -> e.text() != null && e.text().contains("以下是已核实的信息")));
			assertTrue(f.writes.isEmpty());
			assertEquals("[ERROR]", events.getLast().text());
		}
	}

	@Test
	void roundLimitAndLocalFallbackRemainBounded() throws Exception {
		try (var f = new Fixture(List.of(tool("shopping_cart")), false, false, true)) {
			var events = f.events(7L, 31L, "反复查购物车", null).collectList().block(Duration.ofSeconds(8));
			assertEquals(4, f.requests.size());
			assertEquals(List.of("cart:7"), f.lookups);
			assertEquals("[ERROR]", events.getLast().text());
			assertTrue(f.writes.isEmpty());
		}
		try (var f = new Fixture(List.of(), false, false, false)) {
			f.failModel = true;
			var events = f.events(7L, 31L, "怎么查退款进度", 71L).collectList().block(Duration.ofSeconds(8));
			assertEquals(List.of("rules:怎么查退款进度"), f.lookups);
			assertEquals(1, f.requests.size());
			assertTrue(events.stream().allMatch(e -> e.toolStatus() == null));
			assertEquals("[DONE]", events.getLast().text());
			assertTrue(f.writes.getFirst().contains("规则证据"));
		}
	}

	@Test
	void finalRoundTruncationAndCancellationDoNotCreateHistory() throws Exception {
		try (var f = new Fixture(List.of(tool("shopping_cart")), true, false, false)) {
			var events = f.events(7L, 31L, "断流测试", null).collectList().block(Duration.ofSeconds(8));
			assertTrue(events.stream().noneMatch(e -> e.text() != null && e.text().contains("核实正文")));
			assertEquals("[ERROR]", events.getLast().text());
			assertTrue(events.stream().noneMatch(e -> "[DONE]".equals(e.text())));
			assertTrue(f.writes.isEmpty());
			assertEquals(2, f.requests.size());
		}
		try (var f = new Fixture(List.of(tool("shopping_cart")), false, true, false)) {
			var events = new CopyOnWriteArrayList<AiChatService.ChatEvent>();
			var subscription = f.events(7L, 31L, "停止生成", null).subscribe(events::add);
			try {
				assertTrue(f.finalWaiting.await(3, TimeUnit.SECONDS));
				assertEquals(List.of("running", "success"), events.stream().map(e -> e.toolStatus().status()).toList());
			} finally {
				subscription.dispose();
				f.release.countDown();
			}
			assertTrue(f.closed.await(3, TimeUnit.SECONDS));
			assertTrue(f.writes.isEmpty());
			assertEquals(2, f.requests.size());
		}
		try (var f = new Fixture(List.of(tool("shopping_cart")), false, true, false)) {
			String answer = f.ask(7L, 31L, "查询后超时", null);
			assertTrue(answer.contains("购物车事实 7"), answer);
			assertFalse(answer.contains("核实正文"), answer);
			assertTrue(answer.endsWith("[ERROR]"), answer);
			assertTrue(f.writes.isEmpty());
		}
	}

	@Test
	void partialBodyWithIncompleteFinishReasonIsNotSaved() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web()) {
			for (String reason : List.of("length", "content_filter")) {
				f.finalFinish = reason;
				var body = post(web, "", 31L, 7L, "测试正文被截断或过滤");
				assertFalse(body.contains("核实正文"), body);
				assertFailureWithoutSave(body, f);
			}
			assertEquals(2, f.requests.size());
		}
	}

	@Test
	void toolPreambleCannotMakeAnEmptyFinalRoundSavable() throws Exception {
		try (var f = new Fixture(List.of(tool("shopping_cart")), false, false, false); var web = f.web()) {
			f.toolPreamble = "正在查询";
			for (String text : List.of(" ", "[DONE]", "[1]", "参考来源：[1] 示例资料")) {
				f.finalText = text;
				var body = post(web, "?toolStatus=true", 31L, 7L, "帮我看购物车");
				assertFalse(body.contains("正在查询"), body);
				assertTrue(body.contains("\"status\":\"success\""), body);
				assertFailureWithoutSave(body, f);
			}
			assertEquals(8, f.requests.size());
			assertEquals(4, f.lookups.size());
		}
	}

	@Test
	void emptySingleRoundCannotBeSavedThroughBusinessFallback() throws Exception {
		try (var f = new Fixture(List.of(), false, false, false); var web = f.web()) {
			f.finalText = "参考来源：[1] 示例资料";
			for (String reason : List.of("stop", "", "unexpected_provider_reason")) {
				f.finalFinish = reason;
				var body = post(web, "", 31L, 7L, "怎么查退款进度");
				assertFailureWithoutSave(body, f);
				assertTrue(f.lookups.isEmpty());
			}
		}
	}

	@Test
	void stoppedAnswersWithUsageTailSaveBeforeDoneWithOrWithoutTools() throws Exception {
		for (List<Tool> plan : List.of(List.<Tool>of(), List.of(tool("shopping_cart")))) {
			try (var f = new Fixture(plan, false, false, false)) {
				f.toolPreamble = "正在查询";
				f.usageTail = true;
				var events = f.events(7L, 31L, "测试正常结束", null).doOnNext(event -> {
					if ("[DONE]".equals(event.text())) assertEquals(1, f.writes.size());
				}).collectList().block(Duration.ofSeconds(8));
				assertEquals(1, events.stream().filter(event -> "[DONE]".equals(event.text())).count());
				assertEquals("[DONE]", events.getLast().text());
				assertEquals(1, f.writes.size());
			}
		}
	}

	private static void assertFailureWithoutSave(String body, Fixture f) {
		var frames = List.of(body.split("\n\n"));
		assertEquals(1, frames.stream().filter("data:\"[ERROR]\""::equals).count(), body);
		assertFalse(frames.contains("data:\"[DONE]\""), body);
		assertEquals(0, f.writes.size(), body);
	}

	private static JsonNode event(String frame) throws IOException {
		assertTrue(frame.startsWith("event:tool_status\n") || frame.startsWith("event: tool_status\n"), frame);
		String data = frame.substring(frame.indexOf("data:") + 5).strip();
		JsonNode value = JSON.readTree(data);
		assertTrue(value.isObject());
		assertEquals(3, value.size());
		return value;
	}

	private static String post(AnnotationConfigServletWebServerApplicationContext web, String query, Long session, Long user,
	                           String question) throws Exception {
		String url = "http://127.0.0.1:" + web.getWebServer().getPort() + "/api/ai/chat" + query;
		String body = JSON.createObjectNode().put("message", question).put("sessionId", session).toString();
		var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
				.header("Content-Type", "application/json").header("Accept", "text/event-stream")
				.header("Authorization", "Bearer isolated-account")
				.header("X-Test-User", user.toString()).POST(HttpRequest.BodyPublishers.ofString(body)).build();
		var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, response.statusCode(), response.body());
		assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("text/event-stream"));
		return response.body().replace("\r\n", "\n");
	}

	private static JsonNode history(AnnotationConfigServletWebServerApplicationContext web) throws Exception {
		String url = "http://127.0.0.1:" + web.getWebServer().getPort() + "/api/ai/chat/history?sessionId=31";
		var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
				.header("Authorization", "Bearer isolated-account")
				.header("X-Test-User", "7").GET().build();
		var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
		assertEquals(200, response.statusCode(), response.body());
		return JSON.readTree(response.body()).path("data");
	}

	private static String sseAnswer(String body) throws IOException {
		var frames = List.of(body.split("\n\n"));
		assertEquals("data:\"[DONE]\"", frames.getLast(), body);
		assertEquals(1, frames.stream().filter("data:\"[DONE]\""::equals).count(), body);
		var answer = new StringBuilder();
		for (String frame : frames.subList(0, frames.size() - 1)) {
			if (frame.startsWith("data:")) answer.append(JSON.readTree(frame.substring(5)).asText());
		}
		return answer.toString();
	}

	private static final class Fixture implements AutoCloseable {
		final List<String> lookups = new CopyOnWriteArrayList<>();
		final List<String> writes = new CopyOnWriteArrayList<>();
		final List<String> associations = new CopyOnWriteArrayList<>();
		final List<AiMessage> history = new CopyOnWriteArrayList<>();
		final List<JsonNode> requests = new CopyOnWriteArrayList<>();
		final java.util.Map<Long, String> productContexts = new java.util.concurrent.ConcurrentHashMap<>();
		volatile String orderDetailsText;
		final CountDownLatch release = new CountDownLatch(1);
		final CountDownLatch closed = new CountDownLatch(1);
		final CountDownLatch finalWaiting = new CountDownLatch(1);
		final HttpServer provider;
		final AiChatService service;
		final AiChatPersistenceService persistence;
		volatile boolean failModel;
		volatile boolean failSave;
		volatile int saveAttempts;
		volatile boolean failAfterTools;
		volatile String toolPreamble;
		volatile String toolPreambleTail;
		volatile String toolCallText;
		volatile String finalText = "核实正文 [1]\n第二行";
		volatile String finalTextTail;
		volatile String finalFinish = "stop";
		volatile boolean usageTail;
		volatile boolean addressUnavailable;
		volatile boolean cartUnavailable;
		volatile String productQuote = "示例耳机，标价 111.88 元，当前活动价 100.69 元。\n券后价以本人可用优惠券及结算预览为准。";
		volatile List<FavoriteProductVO> favoriteRecords = List.of();
		volatile long favoriteTotal;
		volatile List<BrowseHistoryVO> browseHistoryRecords = List.of();
		volatile long browseHistoryTotal;
		volatile List<String> categoryNames = List.of("替身分类甲", "替身分类乙");
		final CategoryServiceImpl categories = new CategoryServiceImpl(null, redis()) {
			@Override public List<Category> selectList(Integer role) {
				lookups.add("category:" + role);
				if (categoryNames == null) throw new IllegalStateException("categories unavailable");
				return categoryNames.stream().map(name -> {
					var category = new Category();
					category.setName(name);
					return category;
				}).toList();
			}
		};

		Fixture(List<Tool> plan, boolean truncated, boolean waitForCancel, boolean repeat) throws Exception {
			this(plan, truncated, waitForCancel, repeat, null, null);
		}

		Fixture(List<Tool> plan, boolean truncated, boolean waitForCancel, boolean repeat,
		        RagRetrievalService ragOverride, AiKnowledgeService knowledge) throws Exception {
			provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			provider.createContext("/v1/chat/completions", exchange -> {
				try (exchange) {
					var request = JSON.readTree(exchange.getRequestBody());
					requests.add(request);
					if (failModel) {
						exchange.sendResponseHeaders(503, -1);
						return;
					}
					assertTrue(request.path("stream").asBoolean(), "助手不能事先调用分类模型");
					int turn = (int) java.util.stream.StreamSupport.stream(request.path("messages").spliterator(), false)
							.filter(message -> "tool".equals(message.path("role").asText())).count();
					if (failAfterTools && turn > 0) {
						exchange.sendResponseHeaders(503, -1);
						return;
					}
					exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=UTF-8");
					exchange.sendResponseHeaders(200, 0);
					var out = exchange.getResponseBody();
					if (!plan.isEmpty() && (turn == 0 || repeat)) {
						if (toolPreamble != null) {
							var preamble = JSON.createObjectNode().put("role", "assistant").put("content", toolPreamble);
							AiToolCallingHttpTest.chunk(out, preamble.toString(), null);
						}
						if (toolPreambleTail != null) {
							AiToolCallingHttpTest.chunk(out, JSON.createObjectNode().put("content", toolPreambleTail).toString(), null);
						}
						var delta = JSON.createObjectNode().put("role", "assistant");
						if (toolCallText != null) delta.put("content", toolCallText);
						var calls = delta.putArray("tool_calls");
						int index = 0;
						for (Tool tool : plan) {
							var call = calls.addObject().put("index", index).put("type", "function")
									.put("id", "provider_" + turn + "_" + index++);
							call.putObject("function").put("name", tool.name()).put("arguments", tool.arguments());
						}
						AiToolCallingHttpTest.chunk(out, delta.toString(), null);
						AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
					} else {
						var delta = JSON.createObjectNode().put("role", "assistant").put("content", finalText);
						AiToolCallingHttpTest.chunk(out, delta.toString(), null);
						if (finalTextTail != null) {
							AiToolCallingHttpTest.chunk(out, JSON.createObjectNode().put("content", finalTextTail).toString(), null);
						}
						if (truncated) return;
						if (waitForCancel) {
							AiToolCallingHttpTest.chunk(out, "{\"content\":\"\"}", null);
							finalWaiting.countDown();
							try { release.await(5, TimeUnit.SECONDS); }
							catch (InterruptedException e) { Thread.currentThread().interrupt(); }
						}
						AiToolCallingHttpTest.chunk(out, "{}", finalFinish);
					}
					if (usageTail) {
						var usage = JSON.createObjectNode().put("id", "test").put("model", "deepseek-chat");
						usage.putArray("choices");
						usage.putObject("usage").put("prompt_tokens", 3).put("completion_tokens", 2).put("total_tokens", 5);
						out.write(("data: " + usage + "\n\n").getBytes(StandardCharsets.UTF_8));
					}
					out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
				} finally {
					if (waitForCancel && requests.size() > 1) closed.countDown();
				}
			});
			provider.start();
			var client = SpringAiOpenAiCompatibilityTest.configuredClient("http://127.0.0.1:" + provider.getAddress().getPort(), 2_000, 2_000);
			persistence = new AiChatPersistenceService(null, null, null) {
				@Override public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
					var record = new AiMessage();
					record.setRole(1);
					record.setContent("历史来自会话" + sessionId);
					var recent = new java.util.ArrayList<>(List.of(record));
					recent.addAll(history);
					return recent;
				}
				@Override public void saveTurn(Long userId, Long sessionId, String question, String answer) {
					saveAttempts++;
					if (failSave) throw new IllegalStateException("isolated history save failure");
					writes.add(userId + "/" + sessionId + "/" + answer);
					history.add(message(1, question));
					history.add(message(2, answer));
				}
				@Override public SessionSummary updateContext(Long user, Long session, AiSession.ContextType type, Long id) {
					associations.add(user + "/" + session + "/" + type + "/" + id);
					return null;
				}
				@Override public AiSession resolveForChat(Long userId, Long sessionId) {
					var session = new AiSession();
					session.setId(sessionId);
					return session;
				}
			};
			var context = new AiContextService(null, null, null, null, null, null, null, null, null) {
				@Override public String queryPoints(Long userId) {
					lookups.add("points:" + userId);
					return "当前积分余额：110 积分";
				}
				@Override public String queryCurrentProduct(Long productId) {
					lookups.add("currentProduct:" + productId);
					String value = productContexts.get(productId);
					if (value == null) throw new IllegalStateException("product context unavailable");
					return value;
				}
				@Override Order findCurrentOrder(Long userId, Long orderId, boolean addressOnly) {
					lookups.add("order:" + userId + ":" + orderId);
					if (orderId != 71L || userId != 7L) return null;
					var order = order(orderId);
					if (addressOnly) order.setAddress("订单快照样本街71号");
					return order;
				}
				@Override Order findOrder(Long userId, Long orderId, String no, boolean addressOnly) {
					lookups.add("orderNo:" + userId + ":" + no);
					return no != null && userId == 7L ? order(73L) : null;
				}
				@Override String describeCurrentOrder(Order order) {
					lookups.add("detail:" + order.getId());
					return orderDetailsText == null ? "本人订单详情 " + order.getId() : orderDetailsText;
				}
				@Override public String queryOrderCounts(Long userId, List<Integer> statuses) {
					lookups.add("separate:" + userId + ":" + statuses);
					return "待发货 4 笔，待收货 8 笔，合计 12 笔";
				}
			};
			var addressField = AiContextService.class.getDeclaredField("addressService");
			addressField.setAccessible(true);
			addressField.set(context, new AddressServiceImpl() {
				@Override public List<Address> listByUserId(Long userId) {
					lookups.add("address:" + userId);
					if (addressUnavailable) throw new IllegalStateException("address unavailable");
					var entry = new Address();
					entry.setIsDefault(userId == 7L ? 1 : 0);
					entry.setProvince("示例省");
					entry.setCity("样本市");
					entry.setDistrict("样本区");
					entry.setDetailAddress("专属测试街27号");
					entry.setReceiverName(PRIVATE_NAME);
					entry.setReceiverPhone(PRIVATE_PHONE);
					return List.of(entry);
				}
			});
			var refunds = new AiRefundContextService(null) {
				@Override public String queryMyRefunds(Long userId, Long refundId) {
					lookups.add("refunds:" + userId);
					return "本人退款处理中";
				}
			};
			var eligibility = new AiRefundEligibilityService(null, null, null, null) {
				@Override public String describe(Long userId, Long orderId) {
					lookups.add("eligibility:" + userId + ":" + orderId);
					return "本人订单可申请售后";
				}
			};
			var favoriteService = (ProductFavoriteService) Proxy.newProxyInstance(ProductFavoriteService.class.getClassLoader(),
					new Class<?>[]{ProductFavoriteService.class}, (proxy, method, args) -> {
						assertEquals("getFavoritePage", method.getName());
						lookups.add("favorites:" + args[0] + ":" + args[3] + ":" + args[5] + ":" + args[6]);
						return PageResult.of(favoriteRecords, favoriteTotal, 1, 12);
					});
			var historyService = (ProductBrowseHistoryService) Proxy.newProxyInstance(ProductBrowseHistoryService.class.getClassLoader(),
					new Class<?>[]{ProductBrowseHistoryService.class}, (proxy, method, args) -> {
						assertEquals("getHistoryPage", method.getName());
						lookups.add("history:" + args[0] + ":" + args[3] + ":" + args[5] + ":" + args[6]);
						return PageResult.of(browseHistoryRecords, browseHistoryTotal, 1, 12);
					});
			var rag = new RagRetrievalService(null, null) {
				@Override public RagSearchResult searchForAnswer(String query, int topK) {
					lookups.add("rules:" + query);
					return RagSearchResult.fromHits(List.of(new RagHit(new RagChunk("refund", "退款规则", "test.md", 0, "规则证据"), 1)));
				}
			};
			service = new AiChatService(client, knowledge == null ? new AiKnowledgeService(null) : knowledge,
					context, refunds, ragOverride == null ? rag : ragOverride, new AiIntentClassifier(client, JSON),
					persistence, new AiChatMemoryService(persistence, null, null, false), List.of(handler("query_cart", user -> {
						lookups.add("cart:" + user);
						if (cartUnavailable) throw new IllegalStateException("cart unavailable");
						return "购物车事实 " + user;
					}), new CategoryIntentHandler(categories),
					new com.nex.nexmart.service.ai.intent.PointsIntentHandler(context), new AiIntentHandler() {
						@Override public String intent() { return "query_product"; }
						@Override public String handle(IntentResult args, Long userId) {
							lookups.add("product:" + args.getKeyword());
							if (productQuote == null) throw new IllegalStateException("product unavailable");
							return productQuote;
						}
					}, handler("query_coupon", user -> {
						lookups.add("coupon:" + user);
						throw new IllegalStateException("此失败内容不能出现在 SSE");
					})));
			var init = AiChatService.class.getDeclaredMethod("initIntentHandlers");
			init.setAccessible(true);
			init.invoke(service);
			var field = AiChatService.class.getDeclaredField("refundEligibilityService");
			field.setAccessible(true);
			field.set(service, eligibility);
			var recordsField = AiChatService.class.getDeclaredField("aiPersonalRecordService");
			recordsField.setAccessible(true);
			recordsField.set(service, new AiPersonalRecordService(favoriteService, historyService));
		}


		reactor.core.publisher.Flux<AiChatService.ChatEvent> events(Long user, Long session, String question, Long order) {
			return service.chatEvents(user, session, question, null, order, null, true);
		}

		String ask(Long user, Long session, String question, Long order) {
			return String.join("", events(user, session, question, order).filter(e -> e.text() != null)
					.map(AiChatService.ChatEvent::text).collectList().block(Duration.ofSeconds(8)));
		}

		String askProduct(Long user, Long session, String question, Long productId) {
			return String.join("", service.chatEvents(user, session, question, productId, null, null, true)
					.filter(e -> e.text() != null).map(AiChatService.ChatEvent::text)
					.collectList().block(Duration.ofSeconds(8)));
		}

		String lastFacts() {
			return String.join("\n", java.util.stream.StreamSupport.stream(requests.getLast().path("messages").spliterator(), false)
					.filter(m -> m.path("role").asText().equals("tool")).map(m -> m.path("content").asText()).toList());
		}

		AnnotationConfigServletWebServerApplicationContext web() {
			return web(false);
		}

		AnnotationConfigServletWebServerApplicationContext web(boolean secured) {
			var web = new AnnotationConfigServletWebServerApplicationContext();
			web.register(LocalMvc.class);
			if (secured) {
				web.register(com.nex.nexmart.config.SecurityConfig.class);
				web.registerBean(ObjectMapper.class, () -> JSON);
				web.registerBean(com.nex.nexmart.security.JwtAuthenticationFilter.class, () -> {
					var jwt = new com.nex.nexmart.security.JwtUtil() {
						@Override public boolean validateToken(String token) { return "isolated-account".equals(token); }
						@Override public Long getUserId(String token) { return 7L; }
						@Override public String getRole(String token) { return "ROLE_USER"; }
					};
					var users = (com.nex.nexmart.mapper.base.UserMapper) Proxy.newProxyInstance(
							User.class.getClassLoader(), new Class<?>[]{com.nex.nexmart.mapper.base.UserMapper.class},
							(proxy, method, args) -> {
								var user = new User(); user.setId(7L); user.setRole(0); user.setStatus(1); return user;
							});
					return new com.nex.nexmart.security.JwtAuthenticationFilter(jwt, users);
				});
				web.registerBean("securityHttpRegistration", org.springframework.boot.web.servlet.FilterRegistrationBean.class, () -> {
					var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(
							new org.springframework.web.filter.DelegatingFilterProxy("springSecurityFilterChain"));
					registration.setDispatcherTypes(jakarta.servlet.DispatcherType.REQUEST, jakarta.servlet.DispatcherType.ASYNC,
							jakarta.servlet.DispatcherType.ERROR);
					registration.setAsyncSupported(true);
					registration.setOrder(-100);
					return registration;
				});
			}
			var messages = (AiMessageService) Proxy.newProxyInstance(AiMessageService.class.getClassLoader(),
					new Class<?>[]{AiMessageService.class}, (proxy, method, args) -> {
						assertEquals("getHistory", method.getName());
						assertEquals(List.of(7L, 31L), List.of(args));
						return List.copyOf(history);
					});
			web.registerBean(AiChatController.class, () -> new AiChatController(service, null, null, null, null, null, null,
					null, null, messages, persistence, redis(), JSON));
			web.refresh();
			return web;
		}

		@Override public void close() {
			release.countDown();
			provider.stop(0);
		}
	}

	private static AiMessage message(int role, String content) {
		var message = new AiMessage();
		message.setRole(role);
		message.setContent(content);
		return message;
	}

	@Configuration(proxyBeanMethods = false)
	@EnableWebMvc
	static class LocalMvc implements WebMvcConfigurer {
		@Bean TomcatServletWebServerFactory serverFactory() throws IOException {
			var factory = new TomcatServletWebServerFactory(0);
			factory.setAddress(InetAddress.getByName("127.0.0.1"));
			var root = Files.createTempDirectory(Path.of("target"), "nexmart-tool-mvc-").toFile();
			factory.setBaseDirectory(root);
			factory.setDocumentRoot(root);
			return factory;
		}
		@Bean ServletRegistrationBean<DispatcherServlet> dispatcher(WebApplicationContext context) {
			return new ServletRegistrationBean<>(new DispatcherServlet(context), "/");
		}
		@Override public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
			resolvers.add(new HandlerMethodArgumentResolver() {
				@Override public boolean supportsParameter(MethodParameter parameter) {
					return parameter.getParameterType() == SecurityUserDetails.class;
				}
				@Override public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mav,
				                                       NativeWebRequest request, WebDataBinderFactory binder) {
					var user = new User();
					user.setId(Long.valueOf(request.getHeader("X-Test-User")));
					return new SecurityUserDetails(user);
				}
			});
		}
	}

	private static Order order(Long id) {
		var order = new Order();
		order.setId(id);
		return order;
	}

	private static AiIntentHandler handler(String intent, java.util.function.Function<Long, String> result) {
		return new AiIntentHandler() {
			@Override public String intent() { return intent; }
			@Override public String handle(IntentResult args, Long userId) { return result.apply(userId); }
		};
	}

	@SuppressWarnings("unchecked")
	private static StringRedisTemplate redis() {
		return new StringRedisTemplate() {
			@Override public ValueOperations<String, String> opsForValue() {
				return (ValueOperations<String, String>) Proxy.newProxyInstance(ValueOperations.class.getClassLoader(),
						new Class<?>[]{ValueOperations.class}, (proxy, method, args) -> 2L);
			}
		};
	}

	private static Tool tool(String name) { return tool(name, "{}"); }
	private static Tool tool(String name, String arguments) { return new Tool(name, arguments); }
	private record Tool(String name, String arguments) {}
}
