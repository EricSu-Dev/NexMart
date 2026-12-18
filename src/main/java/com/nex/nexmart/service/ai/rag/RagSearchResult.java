package com.nex.nexmart.service.ai.rag;

import java.util.List;

public record RagSearchResult(Status status, List<RagHit> hits) {
	public enum Status { FOUND, INSUFFICIENT, UNAVAILABLE }

	public static RagSearchResult fromHits(List<RagHit> hits) {
		return new RagSearchResult(hits.isEmpty() ? Status.INSUFFICIENT : Status.FOUND, List.copyOf(hits));
	}

	public static RagSearchResult unavailable() {
		return new RagSearchResult(Status.UNAVAILABLE, List.of());
	}

	public String notice() {
		return switch (status) {
			case FOUND -> "";
			case INSUFFICIENT -> "暂未查到相关规定。";
			case UNAVAILABLE -> "暂时无法核实商城相关规定，请稍后重试或联系人工客服。";
		};
	}
}
