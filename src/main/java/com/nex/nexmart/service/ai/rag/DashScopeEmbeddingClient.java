package com.nex.nexmart.service.ai.rag;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Component
public class DashScopeEmbeddingClient {
	public static final int DIMENSIONS = 1024;
	public static final int MAX_BATCH_SIZE = 10;
	private final RestClient restClient;
	private final String apiKey;
	private final String model;

	public DashScopeEmbeddingClient(RestClient.Builder builder,
			@Value("${nexmart.rag.dashscope.api-key:}") String apiKey,
			@Value("${nexmart.rag.dashscope.base-url:https://dashscope.aliyuncs.com/compatible-mode/v1}") String baseUrl,
			@Value("${nexmart.rag.dashscope.model:text-embedding-v4}") String model) {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(10_000);
		factory.setReadTimeout(60_000);
		this.restClient = builder.baseUrl(baseUrl).requestFactory(factory).build();
		this.apiKey = apiKey == null ? "" : apiKey.trim();
		this.model = model;
	}

	public String model() {
		return model;
	}

	public boolean configured() {
		return !apiKey.isBlank();
	}

	public List<List<Double>> embed(List<String> texts) {
		if (texts.isEmpty()) return List.of();
		if (!configured()) throw new IllegalStateException("DASHSCOPE_API_KEY 未配置");
		if (texts.size() > MAX_BATCH_SIZE || texts.stream().anyMatch(String::isBlank)) {
			throw new IllegalArgumentException("每次最多嵌入 10 条非空文本");
		}
		JsonNode response = restClient.post().uri("/embeddings")
				.contentType(MediaType.APPLICATION_JSON)
				.headers(headers -> headers.setBearerAuth(apiKey))
				.body(Map.of("model", model, "input", texts, "dimensions", DIMENSIONS))
				.retrieve().body(JsonNode.class);
		JsonNode data = response == null ? null : response.path("data");
		if (data == null || !data.isArray() || data.size() != texts.size()) {
			throw new IllegalStateException("嵌入接口返回的向量数量不正确");
		}
		List<JsonNode> ordered = new ArrayList<>();
		data.forEach(ordered::add);
		ordered.sort(Comparator.comparingInt(item -> item.path("index").asInt(-1)));
		List<List<Double>> vectors = new ArrayList<>();
		for (int i = 0; i < ordered.size(); i++) {
			JsonNode item = ordered.get(i);
			JsonNode embedding = item.path("embedding");
			if (item.path("index").asInt(-1) != i || !embedding.isArray()
					|| embedding.size() != DIMENSIONS) {
				throw new IllegalStateException("嵌入接口返回了无效向量");
			}
			List<Double> vector = new ArrayList<>(DIMENSIONS);
			for (JsonNode value : embedding) {
				double number = value.asDouble(Double.NaN);
				if (!Double.isFinite(number)) throw new IllegalStateException("嵌入向量含有无效数值");
				vector.add(number);
			}
			vectors.add(List.copyOf(vector));
		}
		return vectors;
	}

	public List<Double> embedQuery(String query) {
		return embed(List.of(query.trim())).getFirst();
	}
}
