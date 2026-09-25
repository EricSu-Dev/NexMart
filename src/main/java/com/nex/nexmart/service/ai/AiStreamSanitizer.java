package com.nex.nexmart.service.ai;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Removes model-generated protocol markers and source lists before they reach SSE or chat history. */
final class AiStreamSanitizer {
	private static final String DONE_MARKER = "[DONE]";
	private static final String[] SOURCE_HEADINGS = {"参考来源：", "参考来源:"};
	private final StringBuilder pending = new StringBuilder();
	private boolean sourceListStarted;

	private AiStreamSanitizer() {}

	static Flux<String> clean(Flux<String> chunks) {
		return Flux.defer(() -> {
			AiStreamSanitizer sanitizer = new AiStreamSanitizer();
			return chunks.<String>handle((chunk, sink) -> {
				String ready = sanitizer.accept(chunk);
				if (!ready.isEmpty()) sink.next(ready);
			}).concatWith(Mono.defer(() -> {
				String remaining = sanitizer.finish();
				return remaining.isEmpty() ? Mono.empty() : Mono.just(remaining);
			}));
		});
	}

	private String accept(String chunk) {
		if (sourceListStarted || chunk == null || chunk.isEmpty()) return "";
		pending.append(chunk);
		String text = pending.toString().replace(DONE_MARKER, "");
		int sourceStart = -1;
		for (String heading : SOURCE_HEADINGS) {
			int index = text.indexOf(heading);
			if (index >= 0 && (sourceStart < 0 || index < sourceStart)) sourceStart = index;
		}
		if (sourceStart >= 0) {
			sourceListStarted = true;
			pending.setLength(0);
			return text.substring(0, sourceStart).stripTrailing();
		}
		int keep = 0;
		for (String marker : new String[]{DONE_MARKER, SOURCE_HEADINGS[0], SOURCE_HEADINGS[1]}) {
			for (int length = 1; length < marker.length(); length++) {
				if (text.endsWith(marker.substring(0, length))) keep = Math.max(keep, length);
			}
		}
		// 暂存来源标题前的空白；若模型开始自行列来源，就不要留下多余空行。
		int whitespaceStart = text.length() - keep;
		while (whitespaceStart > 0 && text.length() - whitespaceStart < 8
				&& Character.isWhitespace(text.charAt(whitespaceStart - 1))) {
			whitespaceStart--;
		}
		keep = text.length() - whitespaceStart;
		int readyLength = text.length() - keep;
		pending.setLength(0);
		pending.append(text, readyLength, text.length());
		return text.substring(0, readyLength);
	}

	private String finish() {
		if (sourceListStarted) return "";
		String remaining = pending.toString();
		pending.setLength(0);
		return remaining;
	}
}
