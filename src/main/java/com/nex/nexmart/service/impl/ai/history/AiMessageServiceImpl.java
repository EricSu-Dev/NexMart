package com.nex.nexmart.service.impl.ai.history;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.service.ai.AiAnswerFormatter;
import com.nex.nexmart.service.intf.ai.history.AiMessageService;
import com.nex.nexmart.mapper.base.AiMessageMapper;
import com.nex.nexmart.service.ai.AiChatPersistenceService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
* @author Eric
*  针对表【ai_message】的数据库操作Service实现
*  2026-04-20 19:32:56
*/
@Service
@RequiredArgsConstructor
public class AiMessageServiceImpl extends ServiceImpl<AiMessageMapper, AiMessage> implements AiMessageService{
	private final AiChatPersistenceService persistence;

	@Override
	public List<AiMessage> getHistory(Long userId, Long sessionId) {
		AiSession session = persistence.resolveSession(userId, sessionId);
		if (session == null) return List.of();

		List<AiMessage> messages = lambdaQuery()
				.eq(AiMessage::getSessionId, session.getId())
				.orderByAsc(AiMessage::getId)
				.list();
		// 旧版本曾把模型生成的控制标记写入历史，只在响应中清理，避免修改存量数据。
		messages.forEach(message -> {
			if (message.getRole() != null && message.getRole() == 2 && message.getContent() != null) {
				message.setContent(AiAnswerFormatter.cleanHistory(message.getContent()));
			}
		});
		return messages;
	}
}
