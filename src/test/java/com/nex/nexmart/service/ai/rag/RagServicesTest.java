package com.nex.nexmart.service.ai.rag;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagServicesTest {
	@Test
	void splitsDocumentsWithStableSourcesAndBoundedChunks() throws IOException {
		List<RagChunk> chunks = new RagDocumentLoader().load();
		assertTrue(chunks.size() >= 10);
		assertTrue(chunks.stream().allMatch(c -> c.content().length() <= 400));
		assertTrue(chunks.stream().allMatch(c -> c.sourcePath().startsWith("rag/nexmart-rules.md#")));
		assertEquals(chunks.size(), chunks.stream().map(RagChunk::sourceKey).distinct().count());
		assertTrue(chunks.stream().anyMatch(c -> c.title().equals("支付与订单超时")
				&& c.content().contains("15 分钟")));
	}
}
