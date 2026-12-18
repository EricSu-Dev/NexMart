package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.nex.nexmart.config.AiConfig;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiConnectionProperties;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.annotation.Tool;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 本机模拟 OpenAI 兼容接口，不使用真实模型或项目业务数据。 */
class SpringAiOpenAiCompatibilityTest {
	static class LocalTestTools {
		@Tool(description = "回显测试参数")
		public String echoValue(String value) { return "工具结果：" + value; }
	}

	@Test
	void executesToolCallAgainstLocalOpenAiCompatibleProtocol() throws Exception {
		var requests = new ArrayList<JsonNode>();
		var json = new ObjectMapper();
		var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/chat/completions", exchange -> {
			requests.add(json.readTree(exchange.getRequestBody()));
			String body = requests.size() == 1
					? "{\"id\":\"test\",\"object\":\"chat.completion\",\"model\":\"deepseek-chat\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"echoValue\",\"arguments\":\"{\\\"value\\\":\\\"测试\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}"
					: "{\"id\":\"test\",\"object\":\"chat.completion\",\"model\":\"deepseek-chat\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"调用完成\"},\"finish_reason\":\"stop\"}]}";
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
			exchange.sendResponseHeaders(200, bytes.length);
			try (var output = exchange.getResponseBody()) { output.write(bytes); }
		});
		server.start();
		try {
			var api = OpenAiApi.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
					.apiKey("local-test-only").build();
			var model = OpenAiChatModel.builder().openAiApi(api)
					.defaultOptions(OpenAiChatOptions.builder().model("deepseek-chat").build()).build();
			String result = ChatClient.create(model).prompt().user("调用回显").tools(new LocalTestTools()).call().content();
			assertEquals("调用完成", result);
			assertEquals(2, requests.size());
			assertEquals("echoValue", requests.getFirst().path("tools").get(0).path("function").path("name").asText());
			assertTrue(requests.getLast().path("messages").toString().contains("工具结果：测试"));
		} finally {
			server.stop(0);
		}
	}

	@Test
	void supportsOrdinaryAndStreamingChatCompletions() throws Exception {
		var requests = new ArrayList<JsonNode>();
		var json = new ObjectMapper();
		var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/chat/completions", exchange -> {
			JsonNode request = json.readTree(exchange.getRequestBody());
			requests.add(request);
			boolean streaming = request.path("stream").asBoolean(false);
			String body = streaming
					? "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"model\":\"deepseek-chat\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"你好\"},\"finish_reason\":null}]}\n\n"
					  + "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"model\":\"deepseek-chat\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"呀\"},\"finish_reason\":null}]}\n\n"
					  + "data: {\"id\":\"test\",\"object\":\"chat.completion.chunk\",\"model\":\"deepseek-chat\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
					  + "data: [DONE]\n\n"
					: "{\"id\":\"test\",\"object\":\"chat.completion\",\"model\":\"deepseek-chat\",\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"普通回答\"},\"finish_reason\":\"stop\"}]}";
			byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream; charset=utf-8" : "application/json; charset=utf-8");
			exchange.sendResponseHeaders(200, bytes.length);
			try (var output = exchange.getResponseBody()) { output.write(bytes); }
		});
		server.start();
		try {
			var api = OpenAiApi.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
					.apiKey("local-test-only").build();
			var model = OpenAiChatModel.builder().openAiApi(api)
					.defaultOptions(OpenAiChatOptions.builder().model("deepseek-chat").build()).build();
			var client = ChatClient.create(model);
			assertEquals("普通回答", client.prompt().user("第一个问题").call().content());
			String response = client.prompt().user("第二个问题").stream().content()
					.collectList().map(parts -> String.join("", parts)).block(Duration.ofSeconds(10));
			assertEquals("你好呀", response);
			assertEquals(2, requests.size());
			assertEquals("deepseek-chat", requests.getFirst().path("model").asText());
			assertFalse(requests.getFirst().path("stream").asBoolean(false));
			assertTrue(requests.getLast().path("stream").asBoolean());
			assertEquals("第二个问题", requests.getLast().path("messages").get(0).path("content").asText());
		} finally {
			server.stop(0);
		}
	}
	@Test
	void configuredClientSendsLiteralTemplatesAndSavesEncodedReplyBeforeDone() throws Exception {
		try (var peer = new ConfiguredPeer(StreamReply.COMPLETE, false)) {
			var chat = new ChatFixture(peer.client(2_000, 2_000));
			String question = "保留 {history} 和 JSON {\"sku\":1}\n第二行\r\n第三行";
			List<String> frames = chat.response(question).doOnNext(frame -> {
				if ("\"[DONE]\"".equals(frame)) assertEquals(1, chat.saved.size());
			}).collectList().block(Duration.ofSeconds(6));
			assertEquals("\"[DONE]\"", frames.getLast());
			assertEquals(1, frames.stream().filter("\"[DONE]\""::equals).count());

			String expected = "  **要点**\n\n- 甲 [1]\n  乙\n\n参考来源：[1] 示例规则";
			StringBuilder decoded = new StringBuilder();
			for (String frame : frames.subList(0, frames.size() - 1)) {
				assertFalse(frame.contains("\n"), "JSON 编码后的 SSE 正文不能含实际换行");
				decoded.append(JSON.readValue(frame, String.class));
			}
			assertEquals(expected, decoded.toString());
			assertEquals(List.of(new SavedTurn(7L, 31L, question, expected)), chat.saved);

			assertEquals(2, peer.requests.size());
			var classifier = peer.requests.getFirst().path("messages");
			assertEquals("system", classifier.get(0).path("role").asText());
			assertTrue(classifier.get(0).path("content").asText().contains("{\"intents\":[],\"keyword\":null"));
			assertEquals("user", classifier.get(1).path("role").asText());
			assertEquals("最近对话：\n用户：历史{question}\n助手：历史回答\n本轮用户：" + question,
					classifier.get(1).path("content").asText());
			var generation = peer.requests.getLast().path("messages");
			assertEquals(List.of("system", "user", "assistant", "user"),
					java.util.stream.StreamSupport.stream(generation.spliterator(), false)
							.map(message -> message.path("role").asText()).toList());
			assertEquals("历史{question}", generation.get(1).path("content").asText());
			assertEquals(question + "\n\n【参考数据】\n【业务数据】\n实际商品 {context}\n【知识库资料】\n[1] 示例规则：规则{question}",
					generation.get(3).path("content").asText());
		}
	}

	@Test
	void configuredSyncTimeoutReachesClassifierFallback() throws Exception {
		try (var peer = new ConfiguredPeer(StreamReply.COMPLETE, true)) {
			var client = peer.client(350, 2_000);
			var result = new AiIntentClassifier(client, JSON).classify("查看订单列表", List.of());
			assertTrue(result.isClassificationFailed());
			assertEquals(List.of("query_order"), result.getIntents());
			assertEquals(1, peer.requests.size());
			assertFalse(peer.requests.getFirst().path("stream").asBoolean(false));
		}
	}

	@Test
	void emptyTimedOutAndTruncatedStreamsCannotSaveAnswers() throws Exception {
		for (var reply : List.of(StreamReply.EMPTY, StreamReply.FIRST_TIMEOUT, StreamReply.TRUNCATED, StreamReply.IDLE_TIMEOUT)) {
			try (var peer = new ConfiguredPeer(reply, false)) {
				var chat = new ChatFixture(peer.client(2_000, 500));
				List<String> frames = chat.response("测试回复").collectList().block(Duration.ofSeconds(6));
				assertEquals("\"[ERROR]\"", frames.getLast(), reply.name());
				assertFalse(frames.contains("\"[DONE]\""), reply.name());
				assertTrue(chat.saved.isEmpty(), reply.name());
				assertEquals(2, peer.requests.size(), "失败的流不能重试：" + reply);
				if (reply == StreamReply.TRUNCATED || reply == StreamReply.IDLE_TIMEOUT) {
					assertEquals("\"部分正文\"", frames.getFirst(), reply.name());
				} else {
					assertEquals("\"抱歉，AI 服务暂时不可用，请稍后重试。\"", frames.get(frames.size() - 2), reply.name());
				}
			}
		}
	}

	@Test
	void cancellationBeforeModelFinishesDoesNotSaveOrSendTerminalFrame() throws Exception {
		try (var peer = new ConfiguredPeer(StreamReply.WAIT_FOR_CANCEL, false)) {
			var chat = new ChatFixture(peer.client(2_000, 2_000));
			var frames = chat.response("取消生成").take(1).collectList().block(Duration.ofSeconds(6));
			assertEquals(List.of("\"部分正文\""), frames);
			peer.release.countDown();
			assertTrue(peer.streamClosed.await(3, TimeUnit.SECONDS));
			assertTrue(chat.saved.isEmpty());
			assertEquals(2, peer.requests.size());
		}
	}

	static ChatClient configuredClient(String baseUrl, int syncTimeoutMillis, int streamTimeoutMillis) {
		var config = new AiConfig();
		var connection = new OpenAiConnectionProperties();
		connection.setApiKey("local-test-only");
		connection.setBaseUrl(baseUrl);
		var properties = new OpenAiChatProperties();
		var factory = new DefaultListableBeanFactory();
		var api = config.openAiApi(connection, properties, factory.getBeanProvider(RestClient.Builder.class),
				factory.getBeanProvider(WebClient.Builder.class), RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER, 1_000, syncTimeoutMillis);
		var model = OpenAiChatModel.builder().openAiApi(api)
				.defaultOptions(OpenAiChatOptions.builder().model("deepseek-chat").build())
				.retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build();
		return config.chatClient(ChatClient.builder(model), streamTimeoutMillis);
	}

	private static final ObjectMapper JSON = new ObjectMapper();
	private enum StreamReply { COMPLETE, EMPTY, FIRST_TIMEOUT, TRUNCATED, IDLE_TIMEOUT, WAIT_FOR_CANCEL }

	private static final class ConfiguredPeer implements AutoCloseable {
		final List<JsonNode> requests = new CopyOnWriteArrayList<>();
		final CountDownLatch release = new CountDownLatch(1);
		final CountDownLatch streamClosed = new CountDownLatch(1);
		final HttpServer server;
		final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

		ConfiguredPeer(StreamReply reply, boolean waitForSync) throws IOException {
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.setExecutor(workers);
			server.createContext("/v1/chat/completions", exchange -> {
				try (exchange) {
					JsonNode request = JSON.readTree(exchange.getRequestBody());
					requests.add(request);
					if (request.path("stream").asBoolean(false)) {
						try {
							stream(exchange, reply);
						} finally {
							streamClosed.countDown();
						}
					} else {
						if (waitForSync) awaitRelease();
						var body = JSON.createObjectNode().put("id", "test").put("object", "chat.completion").put("model", "deepseek-chat");
						body.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop")
								.putObject("message").put("role", "assistant").put("content", "{\"intents\":[],\"knowledgeNeeded\":true}");
						byte[] bytes = JSON.writeValueAsBytes(body);
						exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
						exchange.sendResponseHeaders(200, bytes.length);
						exchange.getResponseBody().write(bytes);
					}
				}
			});
			server.start();
		}

		ChatClient client(int syncTimeoutMillis, int streamTimeoutMillis) {
			return configuredClient("http://127.0.0.1:" + server.getAddress().getPort(), syncTimeoutMillis, streamTimeoutMillis);
		}

		private void stream(HttpExchange exchange, StreamReply reply) throws IOException {
			exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
			exchange.sendResponseHeaders(200, 0);
			OutputStream out = exchange.getResponseBody();
			switch (reply) {
				case COMPLETE -> {
					chunk(out, "  **要点**\n", null);
					chunk(out, "\n- 甲 [1]\n  乙", null);
					chunk(out, "[ER", null);
					chunk(out, "ROR]", null);
				}
				case EMPTY -> chunk(out, " \n", null);
				case FIRST_TIMEOUT -> {
					chunk(out, "", null);
					awaitRelease();
				}
				case TRUNCATED -> {
					chunk(out, "部分正文", null);
					return;
				}
				case IDLE_TIMEOUT, WAIT_FOR_CANCEL -> {
					chunk(out, "部分正文", null);
					// Spring AI 1.1.8 等待后续帧来合并 usage 元数据。
					chunk(out, "", null);
					awaitRelease();
				}
			}
			chunk(out, null, "stop");
			writeEvent(out, "[DONE]");
		}

		private void chunk(OutputStream out, String content, String reason) throws IOException {
			var body = JSON.createObjectNode().put("id", "test").put("object", "chat.completion.chunk").put("model", "deepseek-chat");
			var choice = body.putArray("choices").addObject().put("index", 0).put("finish_reason", reason);
			var delta = choice.putObject("delta");
			if (content != null) delta.put("content", content);
			writeEvent(out, JSON.writeValueAsString(body));
		}

		private void writeEvent(OutputStream out, String data) throws IOException {
			out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
			out.flush();
		}

		private void awaitRelease() {
			try {
				release.await(6, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		@Override
		public void close() {
			release.countDown();
			server.stop(0);
			workers.shutdownNow();
		}
	}

	private record SavedTurn(Long user, Long session, String question, String answer) {}

	private static final class ChatFixture {
		final List<SavedTurn> saved = new CopyOnWriteArrayList<>();
		final AiChatService service;

		ChatFixture(ChatClient client) {
			var persistence = new AiChatPersistenceService(null, null, null) {
				@Override public AiSession resolveForChat(Long userId, Long sessionId) {
					assertEquals(7L, userId);
					assertEquals(31L, sessionId);
					var session = new AiSession();
					session.setId(sessionId);
					session.setContextType(AiSession.ContextType.PRODUCT);
					session.setContextId(9L);
					return session;
				}
				@Override public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
					assertEquals(7L, userId);
					assertEquals(31L, sessionId);
					return List.of(history(1, "历史{question}"), history(2, "历史回答"));
				}
				@Override public void saveTurn(Long userId, Long sessionId, String question, String answer) {
					saved.add(new SavedTurn(userId, sessionId, question, answer));
				}
			};
			var context = new AiContextService(null, null, null, null, null, null, null, null, null) {
				@Override public String queryCurrentProduct(Long productId) {
					assertEquals(9L, productId);
					return "实际商品 {context}";
				}
			};
			var rag = new RagRetrievalService(null, null) {
				@Override public RagSearchResult searchForAnswer(String question, int limit) {
					return RagSearchResult.fromHits(List.of(new RagHit(new RagChunk("test", "示例规则", "test.md", 0, "规则{question}"), 1)));
				}
			};
			service = new AiChatService(client, new AiKnowledgeService(null), context, null, rag, new AiIntentClassifier(client, JSON),
					persistence, new AiChatMemoryService(persistence, null, null, false), List.of());
		}

		Flux<String> response(String question) {
			return service.chat(7L, 31L, question, 9L, null, null).map(text -> {
				try { return JSON.writeValueAsString(text); }
				catch (IOException e) { throw new IllegalStateException(e); }
			});
		}

		private static AiMessage history(int role, String text) {
			var message = new AiMessage();
			message.setRole(role);
			message.setContent(text);
			return message;
		}

	}

}
