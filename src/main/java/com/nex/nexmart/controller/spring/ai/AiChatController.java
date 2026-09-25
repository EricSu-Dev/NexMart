package com.nex.nexmart.controller.spring.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.Result;
import com.nex.nexmart.common.ResultCode;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.vo.AiSearchSuggestVO;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.service.intf.ai.history.AiMessageService;
import com.nex.nexmart.service.ai.AiChatService;
import com.nex.nexmart.service.ai.AiSearchService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Tag(name = "AI小助手")
@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
@Validated
public class AiChatController {

	private final AiChatService aiChatService;
	private final AiSearchService aiSearchService;
	private final AiMessageService aiMessageService;
	private final StringRedisTemplate stringRedisTemplate;
	private final ObjectMapper objectMapper;


	@PostMapping(value = "/chat", produces = "text/event-stream;charset=UTF-8")
	@Operation(summary = "获取对话")
	public Flux<String> chat(@Valid @RequestBody ChatRequest request,
	                         @AuthenticationPrincipal SecurityUserDetails userDetails) {
		Long userId = userDetails.getUser().getId();
		String rateKey = "NexMart:ai:rate:" + userId;
		Long count = stringRedisTemplate.opsForValue().increment(rateKey);
		if (count != null && count == 1) stringRedisTemplate.expire(rateKey, 1, TimeUnit.MINUTES);
		if (count != null && count > 10) {
			throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "提问过于频繁，请稍后再试");
		}
		// JSON 字符串转义换行和空格，避免 SSE 按行传输时丢失文本。
		return aiChatService.chat(userId, request.message()).map(chunk -> {
			try {
				return objectMapper.writeValueAsString(chunk);
			} catch (JsonProcessingException e) {
				throw new IllegalStateException("无法编码 AI 响应", e);
			}
		});
	}

	public record ChatRequest(@NotBlank @Size(max = 500) String message) {}

	@ExceptionHandler(ResponseStatusException.class)
	@ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
	public Result<Void> handleRateLimit(ResponseStatusException exception) {
		return Result.fail(ResultCode.TOO_MANY_REQUESTS);
	}

	// 清空对话历史
	@DeleteMapping("/chat/history")
	@Operation(summary = "清空对话历史")
	public Result<Void> clearHistory(@AuthenticationPrincipal SecurityUserDetails userDetails) {
		aiMessageService.clearHistory(userDetails.getUser().getId());
		return Result.success();
	}

	@GetMapping("/chat/history")
	@Operation(summary = "获取对话历史")
	public Result<List<AiMessage>> getHistory(
			@AuthenticationPrincipal SecurityUserDetails userDetails) {
		return Result.success(aiMessageService.getHistoryByUserId(userDetails.getUser().getId()));
	}

	@GetMapping("/search-suggest")
	@Operation(summary = "搜索建议")
	public Result<AiSearchSuggestVO> searchSuggest(@RequestParam @NotBlank @Size(max = 100) String keyword) {
		return Result.success(aiSearchService.suggest(keyword));
	}

}
