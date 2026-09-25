package com.nex.nexmart.service.ai.rag;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
public class RagRetrievalService {
	private final RagChunkRepository repository;
	private final DashScopeEmbeddingClient embeddings;

	@Value("${nexmart.rag.min-score:0.45}")
	private double minScore;

	public List<RagHit> search(String query, int limit) {
		if (query == null || query.isBlank() || limit <= 0 || !embeddings.configured()) return List.of();
		List<RagIndexedChunk> indexed = repository.findByModel(embeddings.model());
		if (indexed.isEmpty()) return List.of();
		List<Double> queryVector = embeddings.embedQuery(query);
		return indexed.stream()
				.map(item -> new RagHit(item.chunk(),
						0.8 * Math.max(0, cosine(queryVector, item.embedding()))
								+ 0.2 * lexicalScore(query, item.chunk())))
				.filter(hit -> hit.score() >= minScore)
				.sorted(Comparator.comparingDouble(RagHit::score).reversed())
				.limit(limit)
				.toList();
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
