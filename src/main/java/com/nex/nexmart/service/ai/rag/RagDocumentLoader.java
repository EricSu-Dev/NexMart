package com.nex.nexmart.service.ai.rag;

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

@Component
public class RagDocumentLoader {
	private static final int MAX_CHARS = 400;
	private static final int OVERLAP_CHARS = 50;

	public List<RagChunk> load() throws IOException {
		Resource[] resources = new PathMatchingResourcePatternResolver()
				.getResources("classpath*:rag/*.md");
		List<RagChunk> chunks = new ArrayList<>();
		for (Resource resource : resources) {
			String filename = resource.getFilename();
			if (filename == null) continue;
			try (var input = resource.getInputStream()) {
				chunks.addAll(splitMarkdown(filename,
						new String(input.readAllBytes(), StandardCharsets.UTF_8)));
			}
		}
		return chunks.stream().sorted(Comparator.comparing(RagChunk::sourceKey)).toList();
	}

	static List<RagChunk> splitMarkdown(String filename, String markdown) {
		List<RagChunk> chunks = new ArrayList<>();
		String title = "";
		StringBuilder body = new StringBuilder();
		int sectionIndex = 0;
		for (String line : markdown.replace("\r\n", "\n").split("\n")) {
			if (line.startsWith("## ")) {
				appendSection(chunks, filename, title, sectionIndex, body.toString());
				title = line.substring(3).trim();
				sectionIndex++;
				body.setLength(0);
			} else if (sectionIndex > 0) {
				body.append(line).append('\n');
			}
		}
		appendSection(chunks, filename, title, sectionIndex, body.toString());
		return chunks;
	}

	private static void appendSection(List<RagChunk> output, String filename,
			String title, int sectionIndex, String body) {
		String content = body.trim();
		if (title.isBlank() || content.isBlank()) return;
		int index = 0;
		int start = 0;
		while (start < content.length()) {
			int end = Math.min(start + MAX_CHARS, content.length());
			if (end < content.length()) {
				int sentenceEnd = Math.max(content.lastIndexOf('。', end), content.lastIndexOf('\n', end));
				if (sentenceEnd > start + MAX_CHARS / 2) end = sentenceEnd + 1;
			}
			String chunk = content.substring(start, end).trim();
			if (!chunk.isBlank()) {
				String key = filename + "#" + sectionIndex + "-" + index;
				output.add(new RagChunk(key, title, "rag/" + filename + "#" + title, index, chunk));
				index++;
			}
			if (end >= content.length()) break;
			start = Math.max(start + 1, end - OVERLAP_CHARS);
		}
	}
}
