package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.service.ai.intent.CartIntentHandler;
import com.nex.nexmart.service.intf.CartItemService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.advisor.ToolCallAdvisor;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.core.Ordered;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class AiToolCallingHttpTest {
	private static final ObjectMapper JSON = new ObjectMapper();
	record CartInput(String view) {}

	@Test
	void advisorRunsFragmentedCallOnceAndValidatesEachModelRound() throws Exception {
		for (boolean truncated : List.of(false, true)) {
			try (var provider = new Provider(truncated)) {
				var owners = new CopyOnWriteArrayList<Long>();
				CartItemService cartItems = (CartItemService) Proxy.newProxyInstance(CartItemService.class.getClassLoader(),
						new Class<?>[]{CartItemService.class}, (proxy, method, args) -> {
							assertEquals("listCart", method.getName());
							owners.add((Long) args[0]);
							return List.of();
						});
				var cart = new CartIntentHandler(cartItems);
				var tool = FunctionToolCallback.builder("shopping_cart", (CartInput input) -> {
					assertEquals("summary", input.view());
					return cart.handle(new IntentResult(), 7L);
				}).inputType(CartInput.class).description("查询购物车").build();
				var flux = provider.client().prompt().user("查购物车")
						.options(OpenAiChatOptions.builder().internalToolExecutionEnabled(false).build())
						.advisors(ToolCallAdvisor.builder().advisorOrder(Ordered.HIGHEST_PRECEDENCE + 50)
								.suppressToolCallStreaming().build())
						.toolCallbacks(tool).stream().content();
				if (truncated) {
					var error = assertThrows(IllegalStateException.class, () -> flux.collectList().block(Duration.ofSeconds(8)));
					assertTrue(error.getMessage().contains("finish_reason"));
				} else {
					assertEquals("购物车查好了", String.join("", flux.collectList().block(Duration.ofSeconds(8))));
				}
				assertEquals(List.of(7L), owners);
				assertEquals(2, provider.requests.size());
				JsonNode messages = provider.requests.getLast().path("messages");
				assertEquals("tool", messages.get(messages.size() - 1).path("role").asText());
				assertEquals("cart_123", messages.get(messages.size() - 1).path("tool_call_id").asText());
				assertTrue(messages.get(messages.size() - 1).path("content").asText().contains("你的购物车现在是空的"));
			}
		}
	}

	private static final class Provider implements AutoCloseable {
		final List<JsonNode> requests = new CopyOnWriteArrayList<>();
		final HttpServer http;

		Provider(boolean truncated) throws IOException {
			http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			http.createContext("/v1/chat/completions", exchange -> {
				try (exchange) {
					JsonNode request = JSON.readTree(exchange.getRequestBody());
					requests.add(request);
					exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
					exchange.sendResponseHeaders(200, 0);
					OutputStream out = exchange.getResponseBody();
					if (requests.size() == 1) {
						chunk(out, toolDelta(true, "{\"view\":\"sum"), null);
						chunk(out, toolDelta(false, "mary\"}"), null);
						chunk(out, "{}", "tool_calls");
					} else {
						chunk(out, "{\"role\":\"assistant\",\"content\":\"购物车查好了\"}", null);
						if (truncated) return;
						chunk(out, "{}", "stop");
					}
					out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
				}
			});
			http.start();
		}

		org.springframework.ai.chat.client.ChatClient client() {
			return SpringAiOpenAiCompatibilityTest.configuredClient("http://127.0.0.1:" + http.getAddress().getPort(), 2_000, 2_000);
		}

		@Override public void close() { http.stop(0); }
	}

	private static String toolDelta(boolean first, String args) throws IOException {
		var delta = JSON.createObjectNode();
		var call = delta.putArray("tool_calls").addObject().put("index", 0);
		if (first) {
			delta.put("role", "assistant");
			call.put("id", "cart_123").put("type", "function");
		}
		var function = call.putObject("function").put("arguments", args);
		if (first) function.put("name", "shopping_cart");
		return JSON.writeValueAsString(delta);
	}

	static void chunk(OutputStream out, String delta, String finish) throws IOException {
		var body = JSON.createObjectNode().put("id", "test").put("object", "chat.completion.chunk").put("model", "deepseek-chat");
		body.putArray("choices").addObject().put("index", 0).put("finish_reason", finish)
				.set("delta", JSON.readTree(delta));
		out.write(("data: " + JSON.writeValueAsString(body) + "\n\n").getBytes(StandardCharsets.UTF_8));
		out.flush();
	}
}
