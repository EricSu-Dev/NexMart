package com.nex.nexmart.service.ai.rag;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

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

	@Test
	void reindexFailureKeepsExistingRows() throws IOException {
		RagDocumentLoader loader = mock(RagDocumentLoader.class);
		DashScopeEmbeddingClient client = mock(DashScopeEmbeddingClient.class);
		RagChunkRepository repository = mock(RagChunkRepository.class);
		when(client.configured()).thenReturn(true);
		when(loader.load()).thenReturn(List.of(new RagChunk("a", "规则", "rag/a.md#规则", 0, "内容")));
		when(client.embed(anyList())).thenThrow(new IllegalStateException("remote failure"));
		assertThrows(IllegalStateException.class, () -> new RagIndexService(loader, client, repository).reindex());
		verify(repository, never()).replaceAll(anyList());
	}

	@Test
	void ranksSemanticMatchAndSupportsLexicalBaseline() {
		RagChunkRepository repository = mock(RagChunkRepository.class);
		DashScopeEmbeddingClient client = mock(DashScopeEmbeddingClient.class);
		when(client.configured()).thenReturn(true);
		when(client.model()).thenReturn("text-embedding-v4");
		when(client.embedQuery(anyString())).thenReturn(List.of(1.0, 0.0));
		RagChunk match = new RagChunk("a", "退货", "rag/a.md#退货", 0, "完成后可申请退货");
		RagChunk other = new RagChunk("b", "积分", "rag/a.md#积分", 0, "签到获得积分");
		when(repository.findByModel("text-embedding-v4")).thenReturn(List.of(
				new RagIndexedChunk(other, List.of(0.0, 1.0), "text-embedding-v4", "h2"),
				new RagIndexedChunk(match, List.of(1.0, 0.0), "text-embedding-v4", "h1")));
		RagRetrievalService service = new RagRetrievalService(repository, client);
		ReflectionTestUtils.setField(service, "minScore", 0.45);
		assertEquals("a", service.search("怎么退货", 3).getFirst().chunk().sourceKey());
		assertEquals("a", service.lexicalBaseline("怎么退货", 3).getFirst().chunk().sourceKey());
	}
}
