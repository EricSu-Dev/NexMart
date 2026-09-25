package com.nex.nexmart.service.ai;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AiStreamSanitizerTest {
	@Test
	void removesMarkersSplitAcrossChunks() {
		assertEquals("前文后文", String.join("", AiStreamSanitizer.clean(
				Flux.just("前文[", "D", "ONE", "]后文")).collectList().block()));
	}

	@Test
	void keepsOrdinaryBracketsAndPartialMarker() {
		assertEquals("[1] [DON", String.join("", AiStreamSanitizer.clean(
				Flux.just("[1] [DO", "N")).collectList().block()));
	}

	@Test
	void removesModelSourceListSplitAcrossChunks() {
		assertEquals("可以取消。[1]", String.join("", AiStreamSanitizer.clean(
				Flux.just("可以取消。[1]\n\n参", "考来", "源：[1] 内部路径"))
				.collectList().block()));
	}
}
