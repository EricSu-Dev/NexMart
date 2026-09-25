package com.nex.nexmart.service.ai.rag;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.util.List;

@Repository
@RequiredArgsConstructor
public class RagChunkRepository {
	private final JdbcTemplate jdbcTemplate;
	private final ObjectMapper objectMapper;

	@Transactional
	public void replaceAll(List<RagIndexedChunk> chunks) {
		jdbcTemplate.update("DELETE FROM ai_rag_chunk");
		jdbcTemplate.batchUpdate("""
			INSERT INTO ai_rag_chunk
			(source_key, source_title, source_path, chunk_index, content, embedding, embedding_model, content_hash)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?)
			""", chunks, 100, (PreparedStatement ps, RagIndexedChunk item) -> {
			ps.setString(1, item.chunk().sourceKey());
			ps.setString(2, item.chunk().title());
			ps.setString(3, item.chunk().sourcePath());
			ps.setInt(4, item.chunk().chunkIndex());
			ps.setString(5, item.chunk().content());
			ps.setString(6, toJson(item.embedding()));
			ps.setString(7, item.model());
			ps.setString(8, item.contentHash());
		});
	}

	public List<RagIndexedChunk> findByModel(String model) {
		return jdbcTemplate.query("""
			SELECT source_key, source_title, source_path, chunk_index, content,
			       embedding, embedding_model, content_hash
			FROM ai_rag_chunk WHERE embedding_model = ?
			""", (rs, rowNum) -> new RagIndexedChunk(
				new RagChunk(rs.getString("source_key"), rs.getString("source_title"),
						rs.getString("source_path"), rs.getInt("chunk_index"), rs.getString("content")),
				fromJson(rs.getString("embedding")), rs.getString("embedding_model"),
				rs.getString("content_hash")), model);
	}

	public int count() {
		Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ai_rag_chunk", Integer.class);
		return count == null ? 0 : count;
	}

	private String toJson(List<Double> vector) {
		try {
			return objectMapper.writeValueAsString(vector);
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("无法序列化嵌入向量", e);
		}
	}

	private List<Double> fromJson(String json) {
		try {
			return objectMapper.readValue(json, new TypeReference<>() {});
		} catch (JsonProcessingException e) {
			throw new IllegalStateException("无法读取嵌入向量", e);
		}
	}
}
