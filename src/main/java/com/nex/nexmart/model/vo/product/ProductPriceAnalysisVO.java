package com.nex.nexmart.model.vo.product;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ProductPriceAnalysisVO(Status status, BigDecimal currentPrice, BigDecimal originalPrice,
                                     BigDecimal marketLow, BigDecimal marketHigh, String analysis,
                                     String advice, List<Source> sources, String searchedAt,
                                     AnalysisBasis analysisBasis, List<Reference> references) {
	public enum Status { SUPPORTED, INSUFFICIENT, UNAVAILABLE }
	public enum AnalysisBasis { SAME_PRODUCT, WEB_CONTEXT, PRODUCT_ONLY }

	public record Source(String title, String url, BigDecimal price) {}
	public record Reference(String title, String url) {}
}
