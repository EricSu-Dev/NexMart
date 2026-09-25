package com.nex.nexmart.service.ai.rag;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

@Service
@RequiredArgsConstructor
public class RagIndexService {
	private final RagDocumentLoader documentLoader;
	private final DashScopeEmbeddingClient embeddings;
	private final RagChunkRepository repository;

	public ReindexResult reindex() throws IOException {
		if (!embeddings.configured()) throw new IllegalStateException("DASHSCOPE_API_KEY 未配置");
		List<RagChunk> chunks = documentLoader.load();
		if (chunks.isEmpty()) throw new IllegalStateException("没有可索引的商城规则文档");

		// 所有远程嵌入完成后再开启数据库替换事务，失败时保留旧索引。
		List<RagIndexedChunk> indexed = new ArrayList<>(chunks.size());
		for (int start = 0; start < chunks.size(); start += DashScopeEmbeddingClient.MAX_BATCH_SIZE) {
			List<RagChunk> batch = chunks.subList(start,
					Math.min(start + DashScopeEmbeddingClient.MAX_BATCH_SIZE, chunks.size()));
			List<List<Double>> vectors = embeddings.embed(batch.stream()
					.map(chunk -> chunk.title() + "\n" + chunk.content()).toList());
			for (int i = 0; i < batch.size(); i++) {
				RagChunk chunk = batch.get(i);
				indexed.add(new RagIndexedChunk(chunk, vectors.get(i), embeddings.model(),
						sha256(chunk.title() + "\n" + chunk.content())));
			}
		}
		repository.replaceAll(indexed);
		return new ReindexResult(chunks.size(), embeddings.model());
	}

	public record ReindexResult(int chunks, String model) {}

	private static String sha256(String content) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest(content.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 不可用", e);
		}
	}
}
