package com.nex.nexmart.controller.user.home;

import com.nex.nexmart.common.Result;
import com.nex.nexmart.model.vo.home.HomeVO;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.service.intf.home.HomeSectionService;
import com.nex.nexmart.service.intf.home.HomeSectionService.RecommendationFeedbackReason;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "用户端-首页模块接口")
@RestController
@RequestMapping("/api/user/home/section")
@RequiredArgsConstructor
@Slf4j
@Validated
public class UserHomeSectionController {
	private final HomeSectionService homeSectionService;
	@GetMapping
	@Operation(summary = "获取首页模块数据")
	public Result<HomeVO> getHome(@AuthenticationPrincipal SecurityUserDetails userDetails) {
		return Result.success(homeSectionService.getHome(userDetails.getUser().getId()));
	}

	@GetMapping("/public")
	@Operation(summary = "获取公开首页模块数据")
	public Result<HomeVO> getPublicHome() {
		return Result.success(homeSectionService.getHome(null));
	}

	@PostMapping("/recommendations/{productId}/feedback")
	@PreAuthorize("hasRole('USER')")
	@Operation(summary = "提交首页推荐反馈")
	public Result<Void> submitFeedback(@PathVariable @Positive Long productId,
	                                   @Valid @RequestBody FeedbackRequest request,
	                                   @AuthenticationPrincipal SecurityUserDetails userDetails) {
		homeSectionService.submitRecommendationFeedback(userDetails.getUser().getId(), productId, request.reason());
		return Result.success();
	}

	public record FeedbackRequest(@NotNull RecommendationFeedbackReason reason) {}
}
