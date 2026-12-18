package com.nex.nexmart.service.ai.rag;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class RagRetrievalService {
	private final RagChunkRepository repository;
	private final DashScopeEmbeddingClient embeddings;

	@Value("${nexmart.rag.min-score:0.45}")
	private double minScore = 0.45;

	public List<RagHit> search(String query, int limit) {
		return searchIndex(query, limit).hits();
	}

	public RagSearchResult searchForAnswer(String query, int limit) {
		try {
			return searchIndex(query, limit);
		} catch (RuntimeException e) {
			log.warn("商城规则向量检索不可用: {}", e.getClass().getSimpleName());
			return RagSearchResult.unavailable();
		}
	}

	private RagSearchResult searchIndex(String query, int limit) {
		if (query == null || query.isBlank() || limit <= 0) return RagSearchResult.fromHits(List.of());
		if (!embeddings.configured()) return RagSearchResult.unavailable();
		List<RagIndexedChunk> indexed = repository.findByModel(embeddings.model()).stream()
				.filter(item -> usableVector(item.embedding()))
				.toList();
		if (indexed.isEmpty()) return RagSearchResult.unavailable();
		List<Double> queryVector = embeddings.embedQuery(query);
		if (!usableVector(queryVector)) return RagSearchResult.unavailable();
		List<RagIndexedChunk> comparable = indexed.stream()
				.filter(item -> item.embedding().size() == queryVector.size()).toList();
		if (comparable.isEmpty()) return RagSearchResult.unavailable();
		return RagSearchResult.fromHits(comparable.stream()
				.map(item -> new RagHit(item.chunk(),
						0.8 * Math.max(0, cosine(queryVector, item.embedding()))
								+ 0.2 * lexicalScore(query, item.chunk())))
				.filter(hit -> hit.score() >= minScore)
				.sorted(Comparator.comparingDouble(RagHit::score).reversed())
				.limit(limit)
				.toList());
	}

	private static boolean usableVector(List<Double> vector) {
		return vector != null && vector.stream().allMatch(value -> value != null && Double.isFinite(value))
				&& vector.stream().anyMatch(value -> value != 0.0);
	}

	public List<RagHit> lexicalBaseline(String query, int limit) {
		if (query == null || query.isBlank() || limit <= 0) return List.of();
		return repository.findByModel(embeddings.model()).stream()
				.map(item -> new RagHit(item.chunk(), lexicalScore(query, item.chunk())))
				.filter(hit -> hit.score() > 0)
				.sorted(Comparator.comparingDouble(RagHit::score).reversed())
				.limit(limit)
				.toList();
	}

	static double cosine(List<Double> a, List<Double> b) {
		if (a.size() != b.size() || a.isEmpty()) throw new IllegalArgumentException("向量维度不一致");
		double dot = 0, normA = 0, normB = 0;
		for (int i = 0; i < a.size(); i++) {
			dot += a.get(i) * b.get(i);
			normA += a.get(i) * a.get(i);
			normB += b.get(i) * b.get(i);
		}
		return normA == 0 || normB == 0 ? 0 : dot / Math.sqrt(normA * normB);
	}

	static double lexicalScore(String query, RagChunk chunk) {
		String normalized = query.replaceAll("[\\s，。！？、,.!?]", "").toLowerCase();
		String title = chunk.title().toLowerCase();
		String body = chunk.content().toLowerCase();
		if (normalized.length() < 2) return 0;
		int matches = 0;
		for (int i = 0; i < normalized.length() - 1; i++) {
			String pair = normalized.substring(i, i + 2);
			if (title.contains(pair)) matches += 3;
			else if (body.contains(pair)) matches++;
		}
		return Math.min(1.0, matches / (double) (normalized.length() - 1));
	}
}
