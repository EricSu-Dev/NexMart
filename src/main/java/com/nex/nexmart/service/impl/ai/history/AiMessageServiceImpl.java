package com.nex.nexmart.service.impl.ai.history;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.service.ai.AiAnswerFormatter;
import com.nex.nexmart.service.intf.ai.history.AiMessageService;
import com.nex.nexmart.mapper.base.AiMessageMapper;
import com.nex.nexmart.service.intf.ai.history.AiSessionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
* @author Eric
*  针对表【ai_message】的数据库操作Service实现
*  2026-04-20 19:32:56
*/
@Service
@RequiredArgsConstructor
public class AiMessageServiceImpl extends ServiceImpl<AiMessageMapper, AiMessage> implements AiMessageService{
	private final AiSessionService aiSessionService;

	public List<AiMessage> getHistoryByUserId(Long userId) {
		AiSession session = aiSessionService.lambdaQuery()
				.eq(AiSession::getUserId, userId)
				.one();
		if (session == null) return List.of();

		List<AiMessage> messages = lambdaQuery()
				.eq(AiMessage::getSessionId, session.getId())
				.orderByAsc(AiMessage::getCreatedAt)
				.list();
		// 旧版本曾把模型生成的控制标记写入历史，只在响应中清理，避免修改存量数据。
		messages.forEach(message -> {
			if (message.getRole() != null && message.getRole() == 2 && message.getContent() != null) {
				message.setContent(AiAnswerFormatter.cleanHistory(message.getContent()));
			}
		});
		return messages;
	}

	@Transactional
	public void clearHistory(Long userId) {
		// 聊天历史只以 MySQL 为准，避免 Redis 故障阻塞清空操作。
		AiSession session = aiSessionService.lambdaQuery()
						.eq(AiSession::getUserId, userId)
						.one();
		if (session == null) return;

		// 删消息记录
		remove(new LambdaQueryWrapper<AiMessage>()
				.eq(AiMessage::getSessionId, session.getId()));

		// 删session
		aiSessionService.removeById(session.getId());
	}
}




