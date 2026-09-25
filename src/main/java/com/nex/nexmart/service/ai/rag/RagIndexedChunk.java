package com.nex.nexmart.service.ai.rag;

import java.util.List;

public record RagIndexedChunk(RagChunk chunk, List<Double> embedding, String model, String contentHash) {
}
