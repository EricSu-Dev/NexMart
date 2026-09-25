package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.mapper.base.AiMessageMapper;
import com.nex.nexmart.mapper.base.AiSessionMapper;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiSession;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AiChatPersistenceService {
	private final JdbcTemplate jdbcTemplate;
	private final AiSessionMapper sessionMapper;
	private final AiMessageMapper messageMapper;

	@Transactional
	public void saveTurn(Long userId, String question, String answer) {
		// ai_session.user_id 有唯一索引，并发首次提问只会创建一个会话。
		jdbcTemplate.update("INSERT INTO ai_session (user_id) VALUES (?) ON DUPLICATE KEY UPDATE id=id", userId);
		AiSession session = sessionMapper.selectOne(new LambdaQueryWrapper<AiSession>()
				.eq(AiSession::getUserId, userId));
		if (session == null) throw new IllegalStateException("AI 会话创建失败");
		messageMapper.insert(message(session.getId(), 1, question));
		messageMapper.insert(message(session.getId(), 2, answer));
	}

	public List<AiMessage> loadRecent(Long userId, int limit) {
		AiSession session = sessionMapper.selectOne(new LambdaQueryWrapper<AiSession>()
				.eq(AiSession::getUserId, userId));
		if (session == null) return List.of();
		List<AiMessage> newestFirst = messageMapper.selectList(new LambdaQueryWrapper<AiMessage>()
				.eq(AiMessage::getSessionId, session.getId())
				.orderByDesc(AiMessage::getId)
				.last("LIMIT " + Math.max(1, Math.min(limit, 20))));
		List<AiMessage> chronological = new ArrayList<>(newestFirst);
		Collections.reverse(chronological);
		return chronological;
	}

	private AiMessage message(Long sessionId, int role, String content) {
		AiMessage message = new AiMessage();
		message.setSessionId(sessionId);
		message.setRole(role);
		message.setContent(content);
		return message;
	}
}
