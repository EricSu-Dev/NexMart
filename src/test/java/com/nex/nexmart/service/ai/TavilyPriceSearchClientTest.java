package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.nex.nexmart.service.ai.TavilyPriceSearchClient.State.*;
import static org.junit.jupiter.api.Assertions.*;

class TavilyPriceSearchClientTest {
	static final ObjectMapper JSON = new ObjectMapper();
	static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-19T04:00:00Z"), AiProductPriceAnalysisService.CHINA);

	@Test
	void sendsOneBasicSearchUsingTheOfficialRequestShapeAndBearerHeader() throws Exception {
		try (var peer = new Peer()) {
			String query = "玄声 X100 无线耳机 黑色 人民币 售价";
			var result = peer.client("local-test-key").search(query);
			assertEquals(SUCCESS, result.state());
			assertEquals(CLOCK.instant(), result.searchedAt().toInstant());
			assertEquals(1, peer.requests.size());
			var request = peer.requests.getFirst();
			assertEquals("POST", request.method());
			assertEquals("/search", request.path());
			assertEquals("Bearer local-test-key", request.authorization());
			assertEquals(JSON.readTree("""
					{"query":"%s","topic":"general","search_depth":"basic","auto_parameters":false,
					 "max_results":6,"time_range":"week","country":"china",
					 "include_answer":false,"include_raw_content":false,"include_images":false}
					""".formatted(query)), request.body());
		}
	}

	@Test
	void handlesMissingKeyProviderErrorsMalformedAndEmptyResponsesWithoutRetry() throws Exception {
		try (var peer = new Peer()) {
			assertFalse(peer.client("  ").configured());
			assertEquals(NOT_CONFIGURED, peer.client(null).search("商品").state());
			assertTrue(peer.requests.isEmpty());
			var client = peer.client("test");
			for (var response : List.of(
					new Response(401, "{}", AUTHORIZATION), new Response(429, "{}", RATE_LIMITED),
					new Response(503, "{}", PROVIDER_FAILURE), new Response(302, "", PROVIDER_FAILURE),
					new Response(200, "bad JSON", MALFORMED), new Response(200, "", MALFORMED),
					new Response(200, "{\"results\":[{}]}", MALFORMED),
					new Response(200, "{\"results\":[]}", SUCCESS))) {
				peer.status = response.status();
				peer.body = response.body();
				var result = client.search("商品");
				assertEquals(response.state(), result.state());
				assertTrue(result.hits().isEmpty());
				assertNotNull(result.searchedAt());
			}
			assertEquals(8, peer.requests.size());
			assertTrue(peer.requests.stream().allMatch(request -> "/search".equals(request.path())));
		}
	}

	@Test
	void timesOutAResponseBodyThatNeverCompletes() throws Exception {
		try (var peer = new Peer()) {
			peer.delay = true;
			var result = peer.client("test", Duration.ofMillis(600)).search("商品");
			assertEquals(TIMEOUT, result.state());
			assertEquals(1, peer.requests.size());
			assertNotNull(result.searchedAt());
		}
	}

	private record Response(int status, String body, TavilyPriceSearchClient.State state) {}
	record Request(String method, String path, String authorization, JsonNode body) {}

	static final class Peer implements AutoCloseable {
		private final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
		private final CountDownLatch finishBody = new CountDownLatch(1);
		final List<Request> requests = new CopyOnWriteArrayList<>();
		volatile int status = 200;
		volatile String body = "{\"results\":[]}";
		volatile boolean delay;

		Peer() throws IOException {
			server.setExecutor(workers);
			server.createContext("/", exchange -> {
				try (exchange) {
					requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
							exchange.getRequestHeaders().getFirst("Authorization"), JSON.readTree(exchange.getRequestBody())));
					exchange.getResponseHeaders().set("Content-Type", "application/json");
					if (status == 302) exchange.getResponseHeaders().set("Location", "/redirect");
					byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
					exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
					if (delay && !finishBody.await(6, TimeUnit.SECONDS)) return;
					if (bytes.length != 0) exchange.getResponseBody().write(bytes);
				} catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			});
			server.start();
		}

		TavilyPriceSearchClient client(String key) {
			return client(key, Duration.ofSeconds(3));
		}

		TavilyPriceSearchClient client(String key, Duration timeout) {
			return new TavilyPriceSearchClient(JSON, key, endpoint(), timeout, CLOCK);
		}

		URI endpoint() {
			return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/search");
		}

		@Override
		public void close() {
			finishBody.countDown();
			server.stop(0);
			workers.shutdownNow();
		}
	}
}
