package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.springframework.ai.chat.client.ChatClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class StructuredOutputPeer implements AutoCloseable {
	private static final ObjectMapper JSON = new ObjectMapper();
	final List<JsonNode> requests = new CopyOnWriteArrayList<>();
	private final HttpServer server;
	private final CountDownLatch release = new CountDownLatch(1);
	private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

	StructuredOutputPeer(String... replies) throws IOException {
		this(200, false, replies);
	}

	StructuredOutputPeer(int status, boolean delay, String... replies) throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(workers);
		server.createContext("/v1/chat/completions", exchange -> {
			try (exchange) {
				requests.add(JSON.readTree(exchange.getRequestBody()));
				if (delay) {
					try {
						release.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				int index = requests.size() - 1;
				var body = JSON.createObjectNode();
				if (status == 200 && index < replies.length) {
					body.put("id", "test").put("object", "chat.completion").put("model", "deepseek-chat");
					body.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop")
							.putObject("message").put("role", "assistant").put("content", replies[index]);
				}
				byte[] bytes = JSON.writeValueAsBytes(body);
				exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
				exchange.sendResponseHeaders(index >= replies.length && status == 200 ? 500 : status, bytes.length);
				exchange.getResponseBody().write(bytes);
			}
		});
		server.start();
	}

	ChatClient client() {
		return client(2_000);
	}

	ChatClient client(int syncTimeout) {
		return SpringAiOpenAiCompatibilityTest.configuredClient(
				"http://127.0.0.1:" + server.getAddress().getPort(), syncTimeout, 2_000);
	}

	void assertStructuredRequests(int count) {
		assertEquals(count, requests.size());
		for (JsonNode request : requests) {
			assertFalse(request.hasNonNull("tools"));
			assertFalse(request.hasNonNull("response_format"));
			assertTrue(request.path("messages").get(0).path("content").asText().contains("\"$schema\""));
		}
	}

	@Override
	public void close() {
		release.countDown();
		server.stop(0);
		workers.shutdownNow();
	}
}
