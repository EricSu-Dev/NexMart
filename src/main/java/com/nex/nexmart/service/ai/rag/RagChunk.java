package com.nex.nexmart.service.ai.rag;

public record RagChunk(String sourceKey, String title, String sourcePath, int chunkIndex, String content) {
}
