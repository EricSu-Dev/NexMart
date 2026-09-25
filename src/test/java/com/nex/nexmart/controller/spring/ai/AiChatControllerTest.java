package com.nex.nexmart.controller.spring.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.entity.User;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.service.ai.AiChatService;
import com.nex.nexmart.service.ai.AiSearchService;
import com.nex.nexmart.service.intf.ai.history.AiMessageService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiChatControllerTest {
	@Test
	void encodesMultilineReplyAsOneSseDataValue() {
		AiChatService chat = mock(AiChatService.class);
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.increment(anyString())).thenReturn(1L);
		when(chat.chat(7L, "你好")).thenReturn(Flux.just("第一行\n第二行", "[DONE]"));
		AiChatController controller = new AiChatController(chat, mock(AiSearchService.class),
				mock(AiMessageService.class), redis, new ObjectMapper());
		User user = new User();
		user.setId(7L);

		assertEquals(List.of("\"第一行\\n第二行\"", "\"[DONE]\""),
				controller.chat(new AiChatController.ChatRequest("你好"),
						new SecurityUserDetails(user)).collectList().block());
	}

	@Test
	void rejectsEleventhQuestionInMinute() {
		AiChatService chat = mock(AiChatService.class);
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		@SuppressWarnings("unchecked")
		ValueOperations<String, String> values = mock(ValueOperations.class);
		when(redis.opsForValue()).thenReturn(values);
		when(values.increment(anyString())).thenReturn(11L);
		AiChatController controller = new AiChatController(chat, mock(AiSearchService.class),
				mock(AiMessageService.class), redis, new ObjectMapper());
		User user = new User();
		user.setId(7L);

		assertThrows(ResponseStatusException.class, () -> controller.chat(
				new AiChatController.ChatRequest("你好"), new SecurityUserDetails(user)));
		verifyNoInteractions(chat);
	}
}
