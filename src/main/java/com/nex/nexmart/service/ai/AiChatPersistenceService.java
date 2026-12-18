package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.nex.nexmart.common.ResultCode;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.AiMessageMapper;
import com.nex.nexmart.mapper.base.AiSessionMapper;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiSession;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AiChatPersistenceService {
	public static final int MAX_TITLE_LENGTH = 80;

	private final JdbcTemplate jdbcTemplate;
	private final AiSessionMapper sessionMapper;
	private final AiMessageMapper messageMapper;

	@Transactional
	public void saveTurn(Long userId, Long sessionId, String question, String answer) {
		AiSession session = lockSession(userId, sessionId);
		messageMapper.insert(message(sessionId, 1, question));
		messageMapper.insert(message(sessionId, 2, answer));
		sessionMapper.update(null, new LambdaUpdateWrapper<AiSession>()
				.eq(AiSession::getId, sessionId).eq(AiSession::getUserId, userId)
				.set(session.getTitle() == null, AiSession::getTitle, titleFrom(question))
				.set(AiSession::getUpdatedAt, LocalDateTime.now()));
	}

	public List<SessionSummary> listSessions(Long userId) {
		return sessionMapper.selectList(recentSessions(userId).last("LIMIT 50")).stream()
				.map(SessionSummary::from).toList();
	}

	public AiSession createSession(Long userId, AiSession.ContextType type, Long contextId) {
		AiSession session = new AiSession();
		session.setUserId(userId);
		session.setContextType(type);
		session.setContextId(contextId);
		session.setCreatedAt(LocalDateTime.now());
		session.setUpdatedAt(session.getCreatedAt());
		sessionMapper.insert(session);
		return session;
	}

	@Transactional
	public AiSession resolveForChat(Long userId, Long sessionId) {
		if (sessionId != null) return resolveSession(userId, sessionId);

		// 旧客户端没有会话 ID，并发首次提问时复用同一个最近会话。
		jdbcTemplate.queryForObject("SELECT id FROM `user` WHERE id = ? FOR UPDATE", Long.class, userId);
		AiSession recent = resolveSession(userId, null);
		return recent != null ? recent : createSession(userId, null, null);
	}

	public SessionSummary updateContext(Long userId, Long sessionId, AiSession.ContextType type, Long contextId) {
		sessionMapper.update(null, new LambdaUpdateWrapper<AiSession>()
				.eq(AiSession::getUserId, userId).eq(AiSession::getId, sessionId)
				.set(AiSession::getContextType, type)
				.set(AiSession::getContextId, contextId));
		return SessionSummary.from(resolveSession(userId, sessionId));
	}

	public SessionSummary renameSession(Long userId, Long sessionId, String title) {
		String normalized = title.strip();
		if (normalized.isEmpty() || normalized.length() > MAX_TITLE_LENGTH) {
			throw new BusinessException("请输入 1 到 " + MAX_TITLE_LENGTH + " 字的对话名称");
		}
		sessionMapper.update(null, new LambdaUpdateWrapper<AiSession>()
				.eq(AiSession::getUserId, userId).eq(AiSession::getId, sessionId)
				.set(AiSession::getTitle, normalized)
				.setSql("updated_at = updated_at"));
		return SessionSummary.from(resolveSession(userId, sessionId));
	}

	public AiSession resolveSession(Long userId, Long sessionId) {
		return sessionId == null
				? sessionMapper.selectOne(recentSessions(userId).last("LIMIT 1"))
				: requireSession(sessionMapper.selectOne(ownedSession(userId, sessionId)));
	}

	private AiSession lockSession(Long userId, Long sessionId) {
		return requireSession(sessionMapper.selectOne(ownedSession(userId, sessionId).last("FOR UPDATE")));
	}

	@Transactional
	public void clearHistory(Long userId, Long sessionId) {
		AiSession session = resolveSession(userId, sessionId);
		if (session == null) return;
		lockSession(userId, session.getId());
		messageMapper.delete(new LambdaQueryWrapper<AiMessage>().eq(AiMessage::getSessionId, session.getId()));
		sessionMapper.delete(ownedSession(userId, session.getId()));
	}

	public List<AiMessage> loadRecent(Long userId, int limit) {
		return loadRecent(userId, null, limit);
	}

	public List<AiMessage> loadRecent(Long userId, Long sessionId, int limit) {
		AiSession session = resolveSession(userId, sessionId);
		if (session == null) return List.of();
		return messageMapper.selectList(new LambdaQueryWrapper<AiMessage>()
				.eq(AiMessage::getSessionId, session.getId())
				.orderByDesc(AiMessage::getId)
				.last("LIMIT " + Math.max(1, Math.min(limit, 20)))).reversed();
	}

	private static LambdaQueryWrapper<AiSession> recentSessions(Long userId) {
		return new LambdaQueryWrapper<AiSession>().eq(AiSession::getUserId, userId)
				.orderByDesc(AiSession::getUpdatedAt, AiSession::getId);
	}

	private static LambdaQueryWrapper<AiSession> ownedSession(Long userId, Long sessionId) {
		return new LambdaQueryWrapper<AiSession>().eq(AiSession::getUserId, userId).eq(AiSession::getId, sessionId);
	}

	private static AiSession requireSession(AiSession session) {
		if (session == null) throw new BusinessException(ResultCode.NOT_FOUND.getCode(), "该 AI 对话不存在");
		return session;
	}

	private static String titleFrom(String question) {
		String title = question.strip().replaceAll("\\s+", " ");
		int length = title.codePointCount(0, title.length());
		return length > 32 ? title.substring(0, title.offsetByCodePoints(0, 32)) + "…" : title;
	}

	public record SessionSummary(Long id, String title, AiSession.ContextType contextType,
	                             Long contextId, LocalDateTime updatedAt) {
		public static SessionSummary from(AiSession session) {
			return new SessionSummary(session.getId(), session.getTitle() == null ? "新对话" : session.getTitle(),
					session.getContextType(), session.getContextId(), session.getUpdatedAt());
		}
	}

	private AiMessage message(Long sessionId, int role, String content) {
		AiMessage message = new AiMessage();
		message.setSessionId(sessionId);
		message.setRole(role);
		message.setContent(content);
		return message;
	}
}
