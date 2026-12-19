package com.nex.nexmart.controller.spring.ai;

import com.nex.nexmart.common.Result;
import com.nex.nexmart.common.ResultCode;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.service.ai.AiProductPriceAnalysisService;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@Validated
@RequiredArgsConstructor
public class ProductPriceAnalysisController {
	private final AiProductPriceAnalysisService service;

	@PostMapping("/api/ai/product-price-analysis/{productId}")
	@Operation(summary = "分析当前规格的同款参考报价")
	public Result<ProductPriceAnalysisVO> analyze(@PathVariable @Positive Long productId,
	                                             @Valid @RequestBody Request request,
	                                             @AuthenticationPrincipal SecurityUserDetails user) {
		return Result.success(service.analyze(user.getUser().getId(), productId, request.specId()));
	}

	@ExceptionHandler(ResponseStatusException.class)
	@ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
	public Result<Void> handleRateLimit() {
		return Result.fail(ResultCode.TOO_MANY_REQUESTS);
	}

	public record Request(@Positive Long specId) {}
}
