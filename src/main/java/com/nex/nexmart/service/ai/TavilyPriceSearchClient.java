package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
class TavilyPriceSearchClient {
	private static final URI SEARCH = URI.create("https://api.tavily.com/search");
	private static final int MAX_RESULTS = 6;
	private final WebClient client;
	private final ObjectReader reader;
	private final String apiKey;
	private final URI endpoint;
	private final Duration timeout;
	private final Clock clock;

	@Autowired
	TavilyPriceSearchClient(ObjectMapper mapper) {
		this(mapper, System.getenv("TAVILY_API_KEY"), SEARCH, Duration.ofSeconds(4),
				Clock.system(AiProductPriceAnalysisService.CHINA));
	}

	TavilyPriceSearchClient(ObjectMapper mapper, String apiKey, URI endpoint, Duration timeout, Clock clock) {
		this.reader = mapper.readerFor(JsonNode.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
		this.apiKey = apiKey == null ? "" : apiKey.strip();
		this.endpoint = endpoint;
		this.timeout = timeout;
		this.clock = clock;
		HttpClient http = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build();
		this.client = WebClient.builder().clientConnector(new JdkClientHttpConnector(http))
				.codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(128 * 1024)).build();
	}

	boolean configured() {
		return StringUtils.hasText(apiKey);
	}

	SearchResult search(String query) {
		if (!configured()) return SearchResult.failure(State.NOT_CONFIGURED);
		long started = System.nanoTime();
		ZonedDateTime searchedAt = ZonedDateTime.now(clock);
		SearchResult result;
		try {
			// https://docs.tavily.com/documentation/api-reference/endpoint/search
			result = client.post().uri(endpoint).headers(headers -> headers.setBearerAuth(apiKey))
					.contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
					.bodyValue(Map.of("query", query, "topic", "general", "search_depth", "basic",
							"auto_parameters", false, "max_results", MAX_RESULTS, "time_range", "week",
							"include_answer", false, "include_raw_content", false, "include_images", false,
							"country", "china"))
					.exchangeToMono(response -> {
						int status = response.statusCode().value();
						if (status != 200) {
							return Mono.just(SearchResult.failure(switch (status) {
								case 401, 403 -> State.AUTHORIZATION;
								case 429 -> State.RATE_LIMITED;
								default -> State.PROVIDER_FAILURE;
							}));
						}
						return response.bodyToMono(String.class).map(body -> parse(body, searchedAt))
								.defaultIfEmpty(SearchResult.failure(State.MALFORMED));
					})
					.timeout(timeout, Mono.just(SearchResult.failure(State.TIMEOUT))).block();
		} catch (RuntimeException ex) {
			result = SearchResult.failure(State.REQUEST_FAILURE);
		}
		log.info("Tavily price search status={} duration_ms={}", result.state(),
				TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
		return result.state() == State.SUCCESS ? result : new SearchResult(result.state(), List.of(), searchedAt);
	}

	private SearchResult parse(String body, ZonedDateTime searchedAt) {
		try {
			JsonNode root = reader.readTree(body);
			JsonNode entries = root.path("results");
			if (!entries.isArray()) return SearchResult.failure(State.MALFORMED);
			List<SearchHit> hits = new ArrayList<>();
			for (int i = 0; i < Math.min(entries.size(), MAX_RESULTS); i++) {
				JsonNode entry = entries.get(i);
				String title = entry.path("title").textValue();
				String url = entry.path("url").textValue();
				String snippet = entry.path("content").textValue();
				String publishedDate = entry.path("published_date").textValue();
				if (title == null || url == null || snippet == null) return SearchResult.failure(State.MALFORMED);
				hits.add(new SearchHit(title, url, snippet, publishedDate));
			}
			return new SearchResult(State.SUCCESS, List.copyOf(hits), searchedAt);
		} catch (JsonProcessingException e) {
			return SearchResult.failure(State.MALFORMED);
		}
	}

	enum State { SUCCESS, NOT_CONFIGURED, AUTHORIZATION, RATE_LIMITED, PROVIDER_FAILURE, MALFORMED, TIMEOUT, REQUEST_FAILURE }

	record SearchHit(String title, String url, String snippet, String publishedDate) {}

	record SearchResult(State state, List<SearchHit> hits, ZonedDateTime searchedAt) {
		static SearchResult failure(State state) {
			return new SearchResult(state, List.of(), null);
		}
	}
}
