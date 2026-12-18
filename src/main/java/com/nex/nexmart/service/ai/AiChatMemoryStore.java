package com.nex.nexmart.service.ai;

import com.nex.nexmart.model.entity.ai.AiMessage;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

@Repository
@RequiredArgsConstructor
public class AiChatMemoryStore {
	private final JdbcTemplate jdbc;

	// 摘要、进度和未覆盖消息来自同一条查询，避免读取窗口遇到并发推进时出现重复或空档。
	private static final String READ = """
			SELECT s.memory_summary, s.summary_through_message_id, m.id AS message_id, m.role, m.content
			FROM ai_session s
			LEFT JOIN ai_message m ON m.session_id = s.id AND m.id > COALESCE(s.summary_through_message_id, 0)
			WHERE s.user_id = ? AND s.id = ?
			ORDER BY m.id %s LIMIT ?
			""";

	Optional<Snapshot> read(Long userId, Long sessionId, int limit, boolean oldestFirst) {
		return jdbc.query(READ.formatted(oldestFirst ? "ASC" : "DESC"), rs -> {
			if (!rs.next()) return Optional.empty();
			String summary = rs.getString("memory_summary");
			Long through = rs.getObject("summary_through_message_id", Long.class);
			var messages = new ArrayList<AiMessage>();
			do {
				Long id = rs.getObject("message_id", Long.class);
				if (id == null) continue;
				var message = new AiMessage();
				message.setId(id);
				message.setRole(rs.getInt("role"));
				message.setContent(rs.getString("content"));
				messages.add(message);
			} while (rs.next());
			return Optional.of(new Snapshot(summary, through, List.copyOf(oldestFirst ? messages : messages.reversed())));
		}, userId, sessionId, limit);
	}

	boolean advance(Long userId, Long sessionId, Long expectedThrough, long through, String summary) {
		return jdbc.update("""
				UPDATE ai_session
				SET memory_summary = ?, summary_through_message_id = ?, updated_at = updated_at
				WHERE user_id = ? AND id = ? AND summary_through_message_id <=> ?
				""", summary, through, userId, sessionId, expectedThrough) == 1;
	}

	record Snapshot(String summary, Long through, List<AiMessage> messages) {}
}
