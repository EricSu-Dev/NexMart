package com.nex.nexmart.controller.spring.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.Result;
import com.nex.nexmart.common.ResultCode;
import com.nex.nexmart.model.dto.order.OrderPreviewDTO;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.service.ai.AiChatPersistenceService;
import com.nex.nexmart.service.ai.AiChatPersistenceService.SessionSummary;
import com.nex.nexmart.model.vo.AiSearchSuggestVO;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.service.intf.ai.history.AiMessageService;
import com.nex.nexmart.service.ai.AiChatService;
import com.nex.nexmart.service.ai.AiCheckoutCouponService;
import com.nex.nexmart.service.ai.AiHandoffService;
import com.nex.nexmart.service.ai.AiHomeRecommendationService;
import com.nex.nexmart.service.ai.AiPersonalProductSearchService;
import com.nex.nexmart.service.ai.AiPointsMallService;
import com.nex.nexmart.service.ai.AiPriceComparisonService;
import com.nex.nexmart.service.ai.AiProductSearchService;
import com.nex.nexmart.service.ai.AiReviewDraftService;
import com.nex.nexmart.service.ai.AiReviewSummaryService;
import com.nex.nexmart.service.ai.AiSearchService;
import com.nex.nexmart.service.ai.AiSearchRecommendationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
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
	private final AiSearchRecommendationService aiSearchRecommendationService;
	private final AiCheckoutCouponService aiCheckoutCouponService;
	private final AiHandoffService aiHandoffService;
	private final AiHomeRecommendationService aiHomeRecommendationService;
	private final AiPersonalProductSearchService aiPersonalProductSearchService;
	private final AiPointsMallService aiPointsMallService;
	private final AiProductSearchService aiProductSearchService;
	private final AiPriceComparisonService aiPriceComparisonService;
	private final AiReviewDraftService aiReviewDraftService;
	private final AiReviewSummaryService aiReviewSummaryService;
	private final AiMessageService aiMessageService;
	private final AiChatPersistenceService aiChatPersistence;
	private final StringRedisTemplate stringRedisTemplate;
	private final ObjectMapper objectMapper;


	@PostMapping(value = "/chat", produces = "text/event-stream;charset=UTF-8")
	@Operation(summary = "获取对话")
	public Flux<ServerSentEvent<byte[]>> chat(@Valid @RequestBody ChatRequest request,
	                                         @AuthenticationPrincipal SecurityUserDetails userDetails,
	                                         @RequestParam(name = "toolStatus", defaultValue = "false") boolean toolStatus) {
		Long userId = userDetails.getUser().getId();
		checkRateLimit("NexMart:ai:rate:" + userId);
		AiSession session = aiChatPersistence.resolveForChat(userId, request.sessionId());
		Long productId = request.sessionId() == null ? request.productId() : contextId(session, AiSession.ContextType.PRODUCT);
		Long orderId = request.sessionId() == null ? request.orderId() : contextId(session, AiSession.ContextType.ORDER);
		Long refundId = request.sessionId() == null ? request.refundId() : contextId(session, AiSession.ContextType.REFUND);
		// 直接提供 UTF-8 JSON 字节，避免 MVC 默认字符串转换器改写中文或正文换行。
		return aiChatService.chatEvents(userId, session.getId(), request.message(), productId, orderId, refundId, toolStatus)
				.map(frame -> {
					try {
						if (frame.toolStatus() != null) {
							return ServerSentEvent.builder(objectMapper.writeValueAsBytes(frame.toolStatus()))
									.event("tool_status").build();
						}
						return ServerSentEvent.builder(objectMapper.writeValueAsBytes(frame.text())).build();
					} catch (JsonProcessingException e) {
						throw new IllegalStateException("无法编码 AI 响应", e);
					}
				});
	}

	@PostMapping("/handoff-draft")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "整理转人工客服的对话草稿")
	public Result<AiHandoffService.Draft> handoffDraft(@Valid @RequestBody HandoffDraftRequest request,
	                                                 @AuthenticationPrincipal SecurityUserDetails userDetails) {
		Long userId = userDetails.getUser().getId();
		checkRateLimit("NexMart:ai:handoff:rate:" + userId);
		if (request.sessionId() == null) {
			return Result.success(aiHandoffService.prepare(userId, request.orderId(), request.refundId()));
		}
		AiSession session = aiChatPersistence.resolveSession(userId, request.sessionId());
		return Result.success(aiHandoffService.prepare(userId, session.getId(),
				contextId(session, AiSession.ContextType.ORDER), contextId(session, AiSession.ContextType.REFUND)));
	}

	@PostMapping("/product-search")
	@Operation(summary = "将自然语言商品搜索转换为筛选条件")
	public Result<AiProductSearchService.SearchPlan> productSearch(@Valid @RequestBody ProductSearchRequest request,
	                                                            @AuthenticationPrincipal SecurityUserDetails userDetails) {
		checkRateLimit("NexMart:ai:product-search:rate:" + userDetails.getUser().getId());
		return Result.success(aiProductSearchService.interpret(request.question(), request.previous()));
	}

	@GetMapping("/product-search/examples")
	@Operation(summary = "获取可匹配当前商品的搜索示例")
	public Result<List<String>> productSearchExamples() {
		return Result.success(aiProductSearchService.examples());
	}

	@PostMapping("/search-recommendations")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "从当前搜索结果中挑选商品")
	public Result<AiSearchRecommendationService.Recommendation> searchRecommendations(
			@Valid @RequestBody SearchRecommendationRequest request,
			@AuthenticationPrincipal SecurityUserDetails userDetails) {
		checkRateLimit("NexMart:ai:search-recommendations:rate:" + userDetails.getUser().getId());
		return Result.success(aiSearchRecommendationService.recommend(request.filters(), request.page(),
				request.pageSize(), request.visibleIds(), request.question()));
	}

	@GetMapping("/home-recommendation/{productId}")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "查询首页商品推荐的依据")
	public Result<AiHomeRecommendationService.Reason> homeRecommendationFacts(
			@PathVariable @Positive Long productId,
			@AuthenticationPrincipal SecurityUserDetails userDetails) {
		return Result.success(aiHomeRecommendationService.explain(userDetails.getUser().getId(), productId, false));
	}

	@PostMapping("/home-recommendation/{productId}")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "解读首页商品推荐的依据")
	public Result<AiHomeRecommendationService.Reason> homeRecommendation(
			@PathVariable @Positive Long productId,
			@AuthenticationPrincipal SecurityUserDetails userDetails) {
		Long userId = userDetails.getUser().getId();
		checkRateLimit("NexMart:ai:home-recommendation:rate:" + userId);
		return Result.success(aiHomeRecommendationService.explain(userId, productId, true));
	}

	@PostMapping("/personal-product-search")
	@Operation(summary = "用自然语言查找当前用户浏览或收藏的商品")
	public Result<AiPersonalProductSearchService.SearchResult> personalProductSearch(
			@Valid @RequestBody PersonalProductSearchRequest request,
			@AuthenticationPrincipal SecurityUserDetails userDetails) {
		Long userId = userDetails.getUser().getId();
		checkRateLimit("NexMart:ai:personal-product-search:rate:" + userId);
		return Result.success(aiPersonalProductSearchService.search(userId, request.source(), request.question()));
	}

	@PostMapping("/product-price-comparison/{id}")
	@Operation(summary = "解读站内商品比价结果")
	public Result<AiPriceComparisonService.Analysis> analyzePrice(@PathVariable Long id,
	                                                            @AuthenticationPrincipal SecurityUserDetails userDetails) {
		checkRateLimit("NexMart:ai:price-comparison:rate:" + userDetails.getUser().getId());
		return Result.success(aiPriceComparisonService.analyze(id));
	}

	@PostMapping("/points-mall-advice")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "查询积分商城兑换条件")
	public Result<AiPointsMallService.Advice> pointsMallAdvice(
			@Valid @RequestBody PointsMallAdviceRequest request,
			@AuthenticationPrincipal SecurityUserDetails userDetails) {
		Long userId = userDetails.getUser().getId();
		checkRateLimit("NexMart:ai:points-mall:rate:" + userId);
		return Result.success(aiPointsMallService.advise(userId, request.itemId(), request.question()));
	}

	@PostMapping("/review-summary/{productId}")
	@Operation(summary = "总结商品近期买家评价")
	public Result<AiReviewSummaryService.Summary> reviewSummary(@PathVariable @Positive Long productId,
	                                                          @AuthenticationPrincipal SecurityUserDetails userDetails) {
		checkRateLimit("NexMart:ai:review-summary:rate:" + userDetails.getUser().getId());
		return Result.success(aiReviewSummaryService.summarize(productId));
	}

	@PostMapping("/review-draft")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "根据商品评分生成评价草稿")
	public Result<AiReviewDraftService.Draft> reviewDraft(@Valid @RequestBody ReviewDraftRequest request,
	                                                     @AuthenticationPrincipal SecurityUserDetails userDetails) {
		Long userId = userDetails.getUser().getId();
		checkRateLimit("NexMart:ai:review-draft:rate:" + userId);
		return Result.success(aiReviewDraftService.generate(userId, request.orderItemId(), request.productId(),
				request.rating().intValueExact()));
	}

	@PostMapping("/checkout-coupon-advice")
	@Operation(summary = "解读当前结算的优惠券试算")
	public Result<AiCheckoutCouponService.Analysis> checkoutCouponAdvice(
			@Valid @RequestBody OrderPreviewDTO request, @AuthenticationPrincipal SecurityUserDetails userDetails) {
		Long userId = userDetails.getUser().getId();
		checkRateLimit("NexMart:ai:checkout-coupon:rate:" + userId);
		return Result.success(aiCheckoutCouponService.analyze(userId, request));
	}

	private void checkRateLimit(String key) {
		Long count = stringRedisTemplate.opsForValue().increment(key);
		if (count != null && count == 1) stringRedisTemplate.expire(key, 1, TimeUnit.MINUTES);
		if (count != null && count > 10) {
			throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "提问过于频繁，请稍后再试");
		}
	}

	public record ChatRequest(@NotBlank @Size(max = 500) String message, @Positive Long productId,
	                          @Positive Long orderId, @Positive Long refundId, @Positive Long sessionId) {}

	public record ProductSearchRequest(@NotBlank @Size(max = 500) String question,
	                                   AiProductSearchService.Filters previous) {}
	public record SearchRecommendationRequest(@NotBlank @Size(max = 500) String question,
	                                          @NotNull AiProductSearchService.Filters filters,
	                                          @Positive int page, @Positive @Max(24) int pageSize,
	                                          @NotEmpty @Size(max = 24) List<@NotNull @Positive Long> visibleIds) {}
	public record HandoffDraftRequest(@Positive Long orderId, @Positive Long refundId, @Positive Long sessionId) {}
	public record SessionContextRequest(AiSession.ContextType contextType, @Positive Long contextId) {
		private void validate() {
			if ((contextType == null) != (contextId == null)) {
				throw new BusinessException(ResultCode.PARAM_ERROR);
			}
		}
	}
	public record PersonalProductSearchRequest(@NotNull AiPersonalProductSearchService.Source source,
	                                           @NotBlank @Size(max = 200) String question) {}
	public record PointsMallAdviceRequest(@Positive Long itemId, @Size(max = 200) String question) {}
	public record ReviewDraftRequest(@NotNull @Positive Long orderItemId, @NotNull @Positive Long productId,
	                                 @NotNull @Min(1) @Max(5) @Digits(integer = 1, fraction = 0) BigDecimal rating) {}
	public record SessionTitleRequest(@NotBlank @Size(max = AiChatPersistenceService.MAX_TITLE_LENGTH) String title) {}

	@ExceptionHandler(ResponseStatusException.class)
	@ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
	public Result<Void> handleRateLimit(ResponseStatusException exception) {
		return Result.fail(ResultCode.TOO_MANY_REQUESTS);
	}

	private static Long contextId(AiSession session, AiSession.ContextType type) {
		return session.getContextType() == type ? session.getContextId() : null;
	}

	@GetMapping("/chat/sessions")
	@PreAuthorize("hasRole('USER')")
	public Result<List<SessionSummary>> listSessions(@AuthenticationPrincipal SecurityUserDetails userDetails) {
		return Result.success(aiChatPersistence.listSessions(userDetails.getUser().getId()));
	}

	@PostMapping("/chat/sessions")
	@PreAuthorize("hasRole('USER')")
	public Result<SessionSummary> createSession(@Valid @RequestBody SessionContextRequest request,
	                                           @AuthenticationPrincipal SecurityUserDetails userDetails) {
		request.validate();
		return Result.success(SessionSummary.from(aiChatPersistence.createSession(
				userDetails.getUser().getId(), request.contextType(), request.contextId())));
	}

	@PatchMapping("/chat/sessions/{sessionId}/context")
	@PreAuthorize("hasRole('USER')")
	public Result<SessionSummary> updateSessionContext(@PathVariable @Positive Long sessionId,
	                                                  @Valid @RequestBody SessionContextRequest request,
	                                                  @AuthenticationPrincipal SecurityUserDetails userDetails) {
		request.validate();
		return Result.success(aiChatPersistence.updateContext(userDetails.getUser().getId(), sessionId,
				request.contextType(), request.contextId()));
	}

	@PatchMapping("/chat/sessions/{sessionId}/title")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "重命名 AI 对话")
	public Result<SessionSummary> renameSession(@PathVariable @Positive Long sessionId,
	                                            @Valid @RequestBody SessionTitleRequest request,
	                                            @AuthenticationPrincipal SecurityUserDetails userDetails) {
		return Result.success(aiChatPersistence.renameSession(userDetails.getUser().getId(), sessionId, request.title()));
	}

	// 清空对话历史
	@DeleteMapping("/chat/history")
	@Operation(summary = "清空对话历史")
	public Result<Void> clearHistory(@RequestParam(required = false) @Positive Long sessionId,
	                                 @AuthenticationPrincipal SecurityUserDetails userDetails) {
		aiChatPersistence.clearHistory(userDetails.getUser().getId(), sessionId);
		return Result.success();
	}

	@GetMapping("/chat/history")
	@Operation(summary = "获取对话历史")
	public Result<List<AiMessage>> getHistory(@RequestParam(required = false) @Positive Long sessionId,
	                                         @AuthenticationPrincipal SecurityUserDetails userDetails) {
		return Result.success(aiMessageService.getHistory(userDetails.getUser().getId(), sessionId));
	}

	@GetMapping("/search-suggest")
	@Operation(summary = "搜索建议")
	public Result<AiSearchSuggestVO> searchSuggest(@RequestParam @NotBlank @Size(max = 100) String keyword) {
		return Result.success(aiSearchService.suggest(keyword));
	}

}
