package com.nex.nexmart.controller.admin;

import com.nex.nexmart.common.Result;
import com.nex.nexmart.service.ai.rag.DashScopeEmbeddingClient;
import com.nex.nexmart.service.ai.rag.RagChunkRepository;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagIndexService;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

@RestController
@RequestMapping("/api/admin/ai/rag")
@RequiredArgsConstructor
@Validated
public class RagAdminController {
	private final RagIndexService indexService;
	private final RagRetrievalService retrievalService;
	private final RagChunkRepository repository;
	private final DashScopeEmbeddingClient embeddings;

	@GetMapping("/status")
	public Result<RagStatus> status() {
		return Result.success(new RagStatus(repository.count(), embeddings.model(), embeddings.configured()));
	}

	@PostMapping("/reindex")
	public ResponseEntity<Result<RagIndexService.ReindexResult>> reindex() throws IOException {
		if (!embeddings.configured()) {
			return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
					.body(Result.fail(503, "请先配置 DASHSCOPE_API_KEY"));
		}
		return ResponseEntity.ok(Result.success(indexService.reindex()));
	}

	@GetMapping("/search")
	public Result<List<RagHit>> search(@RequestParam @NotBlank @Size(max = 500) String query) {
		return Result.success(retrievalService.search(query, 3));
	}

	@GetMapping("/baseline")
	public Result<List<RagHit>> baseline(@RequestParam @NotBlank @Size(max = 500) String query) {
		return Result.success(retrievalService.lexicalBaseline(query, 3));
	}

	public record RagStatus(int indexedChunks, String embeddingModel, boolean embeddingConfigured) {}
}
