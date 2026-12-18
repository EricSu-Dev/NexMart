package com.nex.nexmart.service.ai;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.config.AiConfig;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.service.ai.intent.AiIntentHandler;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiConnectionProperties;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** G 阶段：AI 轻量可观测性的离线回归，全部使用本机 HTTP 替身，不连接真实模型或数据库。 */
class AiObservabilityTest {
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final long USER_ID = 7L;
	private static final long SESSION_ID = 31L;
	private static final java.util.Map<AiObservability, List<AiObservability.Event>> RECORDERS =
			new java.util.concurrent.ConcurrentHashMap<>();

	record Answer(String value) {}

	@Test
	void localDirectAnswerRecordsOneQuestionAndZeroModelCalls() throws Exception {
		for (boolean toolStatus : List.of(true, false)) {
			var obs = collector();
			try (var f = new ChatFixture((exchange, request, index) -> fail("本地直答不应调用模型"), obs)) {
				var frames = f.events(USER_ID, SESSION_ID, "我有多少订单还没收到退款", toolStatus);
				assertEquals("[DONE]", frames.getLast().text());
				assertEquals(1, frames.stream().filter(e -> "[DONE]".equals(e.text())).count());
				assertEquals(1, f.saves.size());
				assertTrue(f.model.requests.isEmpty());
				assertCounts(obs, 1, 0, 0);
				assertEquals(AiObservability.Result.SUCCESS, only(obs, "assistant_request").result());
			}
		}
	}

	@Test
	void normalStreamingAnswerSplitAcrossFramesRecordsOneQuestionAndOneModelCall() throws Exception {
		var obs = collector();
		try (var f = new ChatFixture((exchange, request, index) -> {
			assertTrue(request.path("stream").asBoolean());
			streamStart(exchange);
			var out = exchange.getResponseBody();
			textFrame(out, "你好", null);
			textFrame(out, "呀", null);
			AiToolCallingHttpTest.chunk(out, "{}", "stop");
			usageFrame(out, 3, 2, 5);
			done(out);
		}, obs)) {
			var frames = f.events(USER_ID, SESSION_ID, "你好", true);
			assertEquals("你好呀[DONE]", frames.stream().filter(e -> e.text() != null)
					.map(AiChatService.ChatEvent::text).collect(Collectors.joining()));
			assertEquals(1, frames.stream().filter(e -> "[DONE]".equals(e.text())).count());
			assertEquals(1, f.saves.size());
			assertEquals(1, f.model.requests.size());
			assertCounts(obs, 1, 1, 0);
			var model = only(obs, "model_call");
			assertEquals("stream", model.mode());
			assertEquals(AiObservability.Result.SUCCESS, model.result());
			assertEquals(new AiObservability.UsageSnapshot(3, 2, 5), model.usage());
		}
	}

	@Test
	void singleToolRoundRecordsTwoModelCallsAndOneToolForBothToolStatusModes() throws Exception {
		for (boolean toolStatus : List.of(true, false)) {
			var obs = collector();
			try (var f = new ChatFixture((exchange, request, index) -> {
				streamStart(exchange);
				var out = exchange.getResponseBody();
				if (index == 0) {
					toolCallFrame(out, "call_1", "shopping_cart", "{}");
					AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
				} else {
					textFrame(out, "购物车已查好", null);
					AiToolCallingHttpTest.chunk(out, "{}", "stop");
					usageFrame(out, 3, 2, 5);
				}
				done(out);
			}, obs)) {
				var frames = f.events(USER_ID, SESSION_ID, "查购物车", toolStatus);
				assertEquals("购物车已查好[DONE]", frames.stream().filter(e -> e.text() != null)
						.map(AiChatService.ChatEvent::text).collect(Collectors.joining()));
				assertEquals(List.of("cart:7"), f.lookups);
				assertEquals(1, f.saves.size());
				assertEquals(2, f.model.requests.size());
				assertCounts(obs, 1, 2, 1);
				assertTrue(ofType(obs, "model_call").stream().allMatch(e -> e.result() == AiObservability.Result.SUCCESS
						&& "stream".equals(e.mode())));
				var tool = only(obs, "tool_call");
				assertEquals("shopping_cart", tool.tool());
				assertEquals(AiObservability.Result.SUCCESS, tool.result());
				var models = ofType(obs, "model_call");
				assertEquals(AiObservability.UsageSnapshot.UNKNOWN, models.getFirst().usage());
				assertEquals(new AiObservability.UsageSnapshot(3, 2, 5), models.getLast().usage());
				if (toolStatus) {
					assertEquals(List.of("running", "success"), frames.stream().filter(e -> e.toolStatus() != null)
							.map(e -> e.toolStatus().status()).toList());
				}
			}
		}
	}

	@Test
	void repeatedToolArgumentsReuseCacheWithoutExtraToolEventOrLookup() throws Exception {
		var obs = collector();
		try (var f = new ChatFixture((exchange, request, index) -> {
			int toolMessages = (int) java.util.stream.StreamSupport.stream(request.path("messages").spliterator(), false)
					.filter(m -> "tool".equals(m.path("role").asText())).count();
			streamStart(exchange);
			var out = exchange.getResponseBody();
			if (toolMessages < 2) {
				toolCallFrame(out, "call_" + toolMessages, "shopping_cart", "{}");
				AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
			} else {
				textFrame(out, "已复用查询结果", null);
				AiToolCallingHttpTest.chunk(out, "{}", "stop");
			}
			done(out);
		}, obs)) {
			String answer = f.ask(USER_ID, SESSION_ID, "连续查购物车", true);
			assertEquals("已复用查询结果[DONE]", answer);
			assertEquals(List.of("cart:7"), f.lookups);
			assertEquals(3, f.model.requests.size());
			assertCounts(obs, 1, 3, 1);
			assertEquals(AiObservability.Result.SUCCESS, only(obs, "tool_call").result());
			assertEquals(AiObservability.Result.SUCCESS, only(obs, "assistant_request").result());
		}
	}

	@Test
	void structuredOutputFormatCorrectionRecordsTwoSyncModelCallsWhileNormalCallRecordsOne() throws Exception {
		var obs = collector();
		try (var model = new LocalModel((exchange, request, index) -> {
			assertFalse(request.path("stream").asBoolean());
			if (index == 0) syncJson(exchange, "PRIVATE_RAW_REPLY", null, null, null);
			else syncJson(exchange, "{\"value\":\"ok\"}", 3, 2, 5);
		})) {
			var client = model.client(obs, 2_000, 2_000);
			var output = new AiStructuredOutput(Answer.class);
			JsonNode parsed = output.call(client, "system", "user");
			assertEquals("ok", parsed.path("value").asText());
			assertEquals(2, model.requests.size());
			assertCounts(obs, 0, 2, 0);
			var calls = ofType(obs, "model_call");
			assertTrue(calls.stream().allMatch(e -> "sync".equals(e.mode())
					&& e.result() == AiObservability.Result.SUCCESS));
			assertEquals(AiObservability.UsageSnapshot.UNKNOWN, calls.getFirst().usage());
			assertEquals(new AiObservability.UsageSnapshot(3, 2, 5), calls.getLast().usage());
		}
		var normalObs = collector();
		try (var model = new LocalModel((exchange, request, index) -> syncJson(exchange, "{\"value\":\"ok\"}", 4, 1, 5))) {
			var client = model.client(normalObs, 2_000, 2_000);
			JsonNode parsed = new AiStructuredOutput(Answer.class).call(client, "system", "user");
			assertEquals("ok", parsed.path("value").asText());
			assertEquals(1, model.requests.size());
			assertCounts(normalObs, 0, 1, 0);
			assertEquals(new AiObservability.UsageSnapshot(4, 1, 5), only(normalObs, "model_call").usage());
		}
	}

	@Test
	void backgroundSummaryRecordsModelCallButNotANewUserQuestion() throws Exception {
		var obs = collector();
		try (var model = new LocalModel((exchange, request, index) -> {
			assertTrue(request.path("stream").asBoolean());
			streamStart(exchange);
			var out = exchange.getResponseBody();
			textFrame(out, "通勤用 ThinkPadX1，预算上限 3000 元。", null);
			AiToolCallingHttpTest.chunk(out, "{}", "stop");
			usageFrame(out, 20, 10, 30);
			done(out);
		})) {
			var client = model.client(obs, 2_000, 2_000);
			var advanced = new AtomicBoolean();
			var store = new AiChatMemoryStore(null) {
				@Override Optional<Snapshot> read(Long userId, Long sessionId, int limit, boolean oldestFirst) {
					var messages = new ArrayList<AiMessage>();
					for (int i = 0; i < 30; i++) {
						var message = new AiMessage();
						message.setId((long) (i + 1));
						message.setRole(i % 2 + 1);
						message.setContent(i % 2 == 0 ? "用户问题" + i : "助手回答" + i);
						messages.add(message);
					}
					return Optional.of(new Snapshot(null, null, messages));
				}

				@Override boolean advance(Long userId, Long sessionId, Long expectedThrough, long through, String summary) {
					advanced.set(true);
					assertEquals(10L, through);
					return true;
				}
			};
			var persistence = new AiChatPersistenceService(null, null, null) {};
			var memory = new AiChatMemoryService(persistence, store, client, true, Runnable::run);
			memory.afterSave(USER_ID, SESSION_ID);
			assertTrue(advanced.get());
			assertEquals(1, model.requests.size());
			assertCounts(obs, 0, 1, 0);
			var call = only(obs, "model_call");
			assertEquals("stream", call.mode());
			assertEquals(AiObservability.Result.SUCCESS, call.result());
			assertEquals(new AiObservability.UsageSnapshot(20, 10, 30), call.usage());
		}
	}

	@Test
	void toolFailureIsRecordedWhileAssistantCanStillSucceedAndEmptyResultIsSuccess() throws Exception {
		var obs = collector();
		try (var f = new ChatFixture((exchange, request, index) -> {
			streamStart(exchange);
			var out = exchange.getResponseBody();
			if (index == 0) {
				toolCallFrame(out, "call_1", "shopping_cart", "{}");
				AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
			} else {
				textFrame(out, "暂时无法查询购物车，请稍后重试。", null);
				AiToolCallingHttpTest.chunk(out, "{}", "stop");
			}
			done(out);
		}, obs)) {
			f.cartFailure = new IllegalStateException("SENSITIVE_TOOL_ERROR_MARKER");
			String answer = f.ask(USER_ID, SESSION_ID, "查购物车", true);
			assertEquals("暂时无法查询购物车，请稍后重试。[DONE]", answer);
			assertEquals(2, f.model.requests.size());
			assertEquals(1, f.saves.size());
			assertCounts(obs, 1, 2, 1);
			assertEquals(AiObservability.Result.FAILURE, only(obs, "tool_call").result());
			assertEquals(AiObservability.Result.SUCCESS, only(obs, "assistant_request").result());
			assertTrue(ofType(obs, "model_call").stream().allMatch(e -> e.result() == AiObservability.Result.SUCCESS));
		}
		var emptyObs = collector();
		try (var f = new ChatFixture((exchange, request, index) -> {
			streamStart(exchange);
			var out = exchange.getResponseBody();
			if (index == 0) {
				toolCallFrame(out, "call_1", "shopping_cart", "{}");
				AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
			} else {
				textFrame(out, "暂无购物车商品。", null);
				AiToolCallingHttpTest.chunk(out, "{}", "stop");
			}
			done(out);
		}, emptyObs)) {
			f.cartResult = null;
			String answer = f.ask(USER_ID, SESSION_ID, "查购物车", true);
			assertEquals("暂无购物车商品。[DONE]", answer);
			assertEquals(AiObservability.Result.SUCCESS, only(emptyObs, "tool_call").result());
			assertCounts(emptyObs, 1, 2, 1);
		}
	}

	@Test
	void truncatedLengthInvalidFinishAndTimeoutStreamsAreNotSuccessAndDoNotCallModelAgain() throws Exception {
		for (String mode : List.of("truncated", "length", "invalid_finish", "timeout")) {
			var obs = collector();
			var ref = new java.util.concurrent.atomic.AtomicReference<ChatFixture>();
			try (var f = new ChatFixture((exchange, request, index) -> {
				streamStart(exchange);
				var out = exchange.getResponseBody();
				textFrame(out, "部分正文", null);
				switch (mode) {
					case "truncated" -> {
						return;
					}
					case "length" -> {
						AiToolCallingHttpTest.chunk(out, "{}", "length");
						done(out);
					}
					case "invalid_finish" -> {
						AiToolCallingHttpTest.chunk(out, "{}", "unexpected_provider_reason");
						done(out);
					}
					case "timeout" -> {
						AiToolCallingHttpTest.chunk(out, "{\"content\":\"\"}", null);
						ref.get().model.release.await(5, TimeUnit.SECONDS);
						return;
					}
					default -> throw new IllegalStateException(mode);
				}
			}, obs, 2_000, mode.equals("timeout") ? 300 : 2_000)) {
				ref.set(f);
				String answer = f.ask(USER_ID, SESSION_ID, "测试异常结束", true);
				if (mode.equals("timeout")) {
					// 模型超时后由现有本地降级逻辑给出已核实资料，助手请求成功但模型调用必须是超时。
					assertTrue(answer.endsWith("[DONE]"), answer);
					assertTrue(answer.contains("暂时无法生成完整回答"), answer);
					assertEquals(1, f.saves.size(), mode);
				} else {
					assertTrue(answer.endsWith("[ERROR]"), mode + " -> " + answer);
					assertFalse(answer.contains("[DONE]"), mode);
					assertTrue(f.saves.isEmpty(), mode);
				}
				assertEquals(1, f.model.requests.size(), mode);
				assertCounts(obs, 1, 1, 0);
				var model = only(obs, "model_call");
				assertEquals(mode.equals("timeout") ? AiObservability.Result.TIMEOUT : AiObservability.Result.FAILURE,
						model.result(), mode);
				assertEquals(mode.equals("timeout") ? AiObservability.Result.SUCCESS : AiObservability.Result.FAILURE,
						only(obs, "assistant_request").result(), mode);
			}
		}
	}

	@Test
	void clientCancellationRecordsCancelledForQuestionAndModelWithoutSaving() throws Exception {
		var obs = collector();
		var ref = new java.util.concurrent.atomic.AtomicReference<ChatFixture>();
		try (var f = new ChatFixture((exchange, request, index) -> {
			streamStart(exchange);
			var out = exchange.getResponseBody();
			textFrame(out, "部分正文", null);
			ref.get().model.release.await(5, TimeUnit.SECONDS);
		}, obs, 2_000, 5_000)) {
			ref.set(f);
			// 模型流仍被本地替身挂起时，模拟客户端断开连接（取消订阅）。
			var subscription = f.service.chatEvents(USER_ID, SESSION_ID, "帮我看看这个商品", null, null, null, true)
					.subscribe(event -> {});
			await(() -> !f.model.requests.isEmpty());
			Thread.sleep(150);
			subscription.dispose();
			f.model.release.countDown();
			assertTrue(f.model.streamClosed.await(3, TimeUnit.SECONDS));
			await(() -> events(obs).size() == 2);
			assertTrue(f.saves.isEmpty());
			assertEquals(1, f.model.requests.size());
			assertCounts(obs, 1, 1, 0);
			assertEquals(AiObservability.Result.CANCELLED, only(obs, "assistant_request").result());
			assertEquals(AiObservability.Result.CANCELLED, only(obs, "model_call").result());
		}
	}

	@Test
	void usageTailRepeatedCumulativeAndMissingAreHandledWithoutSummingFramesOrFabricatingZero() throws Exception {
		for (String mode : List.of("tail", "repeat", "cumulative", "none")) {
			var obs = collector();
			try (var f = new ChatFixture((exchange, request, index) -> {
				streamStart(exchange);
				var out = exchange.getResponseBody();
				textFrame(out, "你好", null);
				AiToolCallingHttpTest.chunk(out, "{}", "stop");
				switch (mode) {
					case "tail" -> usageFrame(out, 3, 2, 5);
					case "repeat" -> {
						usageFrame(out, 3, 2, 5);
						usageFrame(out, 3, 2, 5);
					}
					case "cumulative" -> {
						usageFrame(out, 2, 1, 3);
						usageFrame(out, 4, 2, 6);
					}
					case "none" -> {
					}
					default -> throw new IllegalStateException(mode);
				}
				done(out);
			}, obs)) {
				String answer = f.ask(USER_ID, SESSION_ID, "你好", true);
				assertEquals("你好[DONE]", answer);
				assertCounts(obs, 1, 1, 0);
				var call = only(obs, "model_call");
				assertEquals(AiObservability.Result.SUCCESS, call.result(), mode);
				var expected = switch (mode) {
					case "tail", "repeat" -> new AiObservability.UsageSnapshot(3, 2, 5);
					case "cumulative" -> new AiObservability.UsageSnapshot(4, 2, 6);
					default -> AiObservability.UsageSnapshot.UNKNOWN;
				};
				assertEquals(expected, call.usage(), mode);
				if (mode.equals("none")) {
					assertTrue(call.line().contains("prompt_tokens=unknown completion_tokens=unknown total_tokens=unknown"));
					assertFalse(call.line().contains("total_tokens=0"));
				}
			}
		}
	}

	@Test
	void newMetricsAndLogsDoNotContainSensitiveMarkers() throws Exception {
		var logger = (Logger) LoggerFactory.getLogger(AiObservability.class);
		var appender = new ListAppender<ILoggingEvent>();
		appender.start();
		logger.addAppender(appender);
		try {
			var obs = new AiObservability();
			String question = "SENSITIVE_QUESTION_MARKER 订单号 NX_SENSITIVE_2026 手机 13800138000 "
					+ "地址备注 SENSITIVE_ADDRESS_MARKER 退款多久到账？";
			try (var f = new ChatFixture((exchange, request, index) -> {
				streamStart(exchange);
				var out = exchange.getResponseBody();
				if (index == 0) {
					toolCallFrame(out, "call_1", "shop_rules", "{\"topic\":\"SENSITIVE_TOOL_ARG_MARKER\"}");
					AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
				} else {
					textFrame(out, "SENSITIVE_ANSWER_MARKER", null);
					AiToolCallingHttpTest.chunk(out, "{}", "stop");
				}
				done(out);
			}, obs)) {
				f.ragResult = "SENSITIVE_TOOL_RESULT_MARKER 规则证据";
				String answer = f.ask(987654321L, 123456789L, question, true);
				assertTrue(answer.contains("SENSITIVE_ANSWER_MARKER"), answer);
				assertEquals(1, f.saves.size());
			}
			try (var f = new ChatFixture((exchange, request, index) -> {
				streamStart(exchange);
				var out = exchange.getResponseBody();
				if (index == 0) {
					toolCallFrame(out, "call_1", "shopping_cart", "{}");
					AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
				} else {
					textFrame(out, "SENSITIVE_ANSWER_MARKER 降级回答", null);
					AiToolCallingHttpTest.chunk(out, "{}", "stop");
				}
				done(out);
			}, obs)) {
				f.cartFailure = new IllegalStateException("SENSITIVE_TOOL_ERROR_MARKER");
				f.ask(987654321L, 123456789L, question, true);
			}
			var lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
			assertEquals(8, lines.size(), lines.toString());
			assertTrue(lines.stream().allMatch(line -> line.startsWith("AI_OBS ")));
			String logs = String.join("\n", lines);
			for (String marker : List.of("SENSITIVE_QUESTION_MARKER", "NX_SENSITIVE_2026", "13800138000",
					"SENSITIVE_ADDRESS_MARKER", "SENSITIVE_TOOL_ARG_MARKER", "SENSITIVE_TOOL_RESULT_MARKER",
					"SENSITIVE_ANSWER_MARKER", "SENSITIVE_TOOL_ERROR_MARKER", "987654321", "123456789")) {
				assertFalse(logs.contains(marker), "新增日志泄露敏感标记: " + marker + "\n" + logs);
			}
			assertTrue(logs.contains("event=model_call mode=stream result=success"));
			assertTrue(logs.contains("event=tool_call tool=shop_rules result=success"));
			assertTrue(logs.contains("event=tool_call tool=shopping_cart result=failure"));
			assertTrue(logs.contains("event=assistant_request result=success"));
		} finally {
			logger.detachAppender(appender);
			appender.stop();
		}
	}

	private static AiObservability collector() {
		var events = new CopyOnWriteArrayList<AiObservability.Event>();
		var observability = new AiObservability(events::add);
		RECORDERS.put(observability, events);
		return observability;
	}

	private static List<AiObservability.Event> ofType(AiObservability obs, String type) {
		return events(obs).stream().filter(event -> type.equals(event.type())).toList();
	}

	private static AiObservability.Event only(AiObservability obs, String type) {
		var list = ofType(obs, type);
		assertEquals(1, list.size(), type + " events=" + list);
		return list.getFirst();
	}

	private static void assertCounts(AiObservability obs, int requests, int models, int tools) {
		int expected = requests + models + tools;
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
		while (events(obs).size() < expected && System.nanoTime() < deadline) {
			try {
				Thread.sleep(10);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			}
		}
		var all = events(obs);
		assertEquals(requests, all.stream().filter(e -> "assistant_request".equals(e.type())).count(), all.toString());
		assertEquals(models, all.stream().filter(e -> "model_call".equals(e.type())).count(), all.toString());
		assertEquals(tools, all.stream().filter(e -> "tool_call".equals(e.type())).count(), all.toString());
	}

	private static List<AiObservability.Event> events(AiObservability obs) {
		var events = RECORDERS.get(obs);
		assertNotNull(events, "不是测试收集器");
		return List.copyOf(events);
	}

	private static void await(Supplier<Boolean> condition) throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
		while (!condition.get() && System.nanoTime() < deadline) Thread.sleep(10);
		assertTrue(condition.get(), "等待可观测性终态事件超时");
	}

	private static void streamStart(HttpExchange exchange) throws IOException {
		exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
		exchange.sendResponseHeaders(200, 0);
	}

	private static void textFrame(OutputStream out, String content, String finish) throws IOException {
		AiToolCallingHttpTest.chunk(out, JSON.createObjectNode().put("role", "assistant").put("content", content).toString(), finish);
	}

	private static void toolCallFrame(OutputStream out, String id, String name, String arguments) throws IOException {
		var delta = JSON.createObjectNode().put("role", "assistant");
		delta.putArray("tool_calls").addObject().put("index", 0).put("id", id).put("type", "function")
				.putObject("function").put("name", name).put("arguments", arguments);
		AiToolCallingHttpTest.chunk(out, delta.toString(), null);
	}

	private static void usageFrame(OutputStream out, int prompt, int completion, int total) throws IOException {
		var body = JSON.createObjectNode().put("id", "test").put("model", "deepseek-chat");
		body.putArray("choices");
		body.putObject("usage").put("prompt_tokens", prompt).put("completion_tokens", completion).put("total_tokens", total);
		out.write(("data: " + JSON.writeValueAsString(body) + "\n\n").getBytes(StandardCharsets.UTF_8));
		out.flush();
	}

	private static void done(OutputStream out) throws IOException {
		out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
		out.flush();
	}

	private static void syncJson(HttpExchange exchange, String content, Integer prompt, Integer completion, Integer total)
			throws IOException {
		var body = JSON.createObjectNode().put("id", "test").put("object", "chat.completion").put("model", "deepseek-chat");
		body.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop")
				.putObject("message").put("role", "assistant").put("content", content);
		if (prompt != null) body.putObject("usage").put("prompt_tokens", prompt)
				.put("completion_tokens", completion).put("total_tokens", total);
		byte[] bytes = JSON.writeValueAsBytes(body);
		exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		exchange.sendResponseHeaders(200, bytes.length);
		try (var out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	private static final class LocalModel implements AutoCloseable {
		@FunctionalInterface
		interface Responder {
			void respond(HttpExchange exchange, JsonNode request, int index) throws Exception;
		}

		final List<JsonNode> requests = new CopyOnWriteArrayList<>();
		final CountDownLatch release = new CountDownLatch(1);
		final CountDownLatch streamClosed = new CountDownLatch(1);
		final HttpServer server;
		final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
		volatile Responder responder;

		LocalModel(Responder responder) throws IOException {
			this.responder = responder;
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.setExecutor(workers);
			server.createContext("/v1/chat/completions", exchange -> {
				try (exchange) {
					JsonNode request = JSON.readTree(exchange.getRequestBody());
					int index = requests.size();
					requests.add(request);
					responder.respond(exchange, request, index);
				} catch (Exception ignored) {
					// 客户端超时或取消会关闭连接，本地替身无需处理写回失败。
				} finally {
					streamClosed.countDown();
				}
			});
			server.start();
		}

		ChatClient client(AiObservability observability, int syncTimeoutMillis, int streamTimeoutMillis) {
			var config = new AiConfig();
			var connection = new OpenAiConnectionProperties();
			connection.setApiKey("local-test-only");
			connection.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
			var properties = new OpenAiChatProperties();
			var factory = new DefaultListableBeanFactory();
			var api = config.openAiApi(connection, properties, factory.getBeanProvider(RestClient.Builder.class),
					factory.getBeanProvider(WebClient.Builder.class), RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER,
					1_000, syncTimeoutMillis);
			var model = OpenAiChatModel.builder().openAiApi(api)
					.defaultOptions(OpenAiChatOptions.builder().model("deepseek-chat").build())
					.retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
			return config.chatClient(ChatClient.builder(model), streamTimeoutMillis, observability);
		}

		@Override
		public void close() {
			release.countDown();
			server.stop(0);
			workers.shutdownNow();
		}
	}

	private static final class ChatFixture implements AutoCloseable {
		final List<String> saves = new CopyOnWriteArrayList<>();
		final List<String> lookups = new CopyOnWriteArrayList<>();
		final AiObservability observability;
		final LocalModel model;
		final ChatClient client;
		final AiChatService service;
		final AiChatPersistenceService persistence;
		volatile String cartResult = "购物车事实 7";
		volatile RuntimeException cartFailure;
		volatile String ragResult = "规则证据";

		ChatFixture(LocalModel.Responder responder, AiObservability observability) throws Exception {
			this(responder, observability, 2_000, 2_000);
		}

		ChatFixture(LocalModel.Responder responder, AiObservability observability,
		            int syncTimeoutMillis, int streamTimeoutMillis) throws Exception {
			this.observability = observability;
			this.model = new LocalModel(responder);
			this.client = model.client(observability, syncTimeoutMillis, streamTimeoutMillis);
			persistence = new AiChatPersistenceService(null, null, null) {
				@Override public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
					return List.of();
				}

				@Override public void saveTurn(Long userId, Long sessionId, String question, String answer) {
					saves.add(answer);
				}
			};
			var context = new AiContextService(null, null, null, null, null, null, null, null, null);
			var rag = new RagRetrievalService(null, null) {
				@Override public RagSearchResult searchForAnswer(String query, int topK) {
					lookups.add("rules:" + query);
					return RagSearchResult.fromHits(List.of(new RagHit(
							new RagChunk("refund", "退款规则", "test.md", 0, ragResult), 1)));
				}
			};
			var handlers = List.<AiIntentHandler>of(new AiIntentHandler() {
				@Override public String intent() {
					return "query_cart";
				}

				@Override public String handle(IntentResult args, Long userId) {
					lookups.add("cart:" + userId);
					if (cartFailure != null) throw cartFailure;
					return cartResult;
				}
			});
			service = new AiChatService(client, new AiKnowledgeService(null), context, null, rag,
					new AiIntentClassifier(client, JSON), persistence,
					new AiChatMemoryService(persistence, null, null, false), handlers);
			service.useObservability(observability);
			var init = AiChatService.class.getDeclaredMethod("initIntentHandlers");
			init.setAccessible(true);
			init.invoke(service);
			var eligibility = AiChatService.class.getDeclaredField("refundEligibilityService");
			eligibility.setAccessible(true);
			eligibility.set(service, new AiRefundEligibilityService(null, null, null, null));
		}

		List<AiChatService.ChatEvent> events(long user, long session, String question, boolean toolStatus) {
			return service.chatEvents(user, session, question, null, null, null, toolStatus)
					.collectList().block(Duration.ofSeconds(8));
		}

		String ask(long user, long session, String question, boolean toolStatus) {
			return events(user, session, question, toolStatus).stream()
					.filter(event -> event.text() != null)
					.map(AiChatService.ChatEvent::text)
					.collect(Collectors.joining());
		}

		@Override
		public void close() {
			model.close();
		}
	}
}
