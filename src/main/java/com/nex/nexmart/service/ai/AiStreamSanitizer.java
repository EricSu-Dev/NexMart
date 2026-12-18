package com.nex.nexmart.service.ai;

import java.util.function.IntPredicate;
import java.util.regex.Pattern;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Removes model-generated protocol markers and source lists before they reach SSE or chat history. */
public final class AiStreamSanitizer {
	private static final String[] CONTROL_MARKERS = {"[DONE]", "[ERROR]"};
	private static final String[] SOURCE_HEADINGS = {"参考来源：", "参考来源:"};
	private static final Pattern CITATION = Pattern.compile("\\[(\\d{1,9})]");
	private static final Pattern CITATION_PREFIX = Pattern.compile("\\[\\d{0,9}$");
	private final StringBuilder pending = new StringBuilder();
	private final IntPredicate validCitation;
	private boolean sourceListStarted;

	private AiStreamSanitizer(IntPredicate validCitation) {
		this.validCitation = validCitation;
	}

	static Flux<String> clean(Flux<String> chunks) {
		return clean(chunks, ignored -> true);
	}

	static Flux<String> clean(Flux<String> chunks, IntPredicate validCitation) {
		return Flux.defer(() -> {
			AiStreamSanitizer sanitizer = new AiStreamSanitizer(validCitation);
			return chunks.<String>handle((chunk, sink) -> {
				String ready = sanitizer.accept(chunk);
				if (!ready.isEmpty()) sink.next(ready);
			}).concatWith(Mono.defer(() -> {
				String remaining = sanitizer.finish();
				return remaining.isEmpty() ? Mono.empty() : Mono.just(remaining);
			}));
		});
	}

	public static boolean hasAnswerText(String modelText) {
		var sanitizer = new AiStreamSanitizer(ignored -> true);
		String body = sanitizer.accept(modelText) + sanitizer.finish();
		return CITATION.matcher(body).replaceAll("").codePoints()
				.anyMatch(ch -> !Character.isWhitespace(ch) && !Character.isSpaceChar(ch) && "*#_>`-".indexOf(ch) < 0);
	}

	private String accept(String chunk) {
		if (sourceListStarted || chunk == null || chunk.isEmpty()) return "";
		pending.append(chunk);
		String text = pending.toString();
		for (String marker : CONTROL_MARKERS) text = text.replace(marker, "");
		int sourceStart = -1;
		for (String heading : SOURCE_HEADINGS) {
			int index = text.indexOf(heading);
			if (index >= 0 && (sourceStart < 0 || index < sourceStart)) sourceStart = index;
		}
		if (sourceStart >= 0) {
			sourceListStarted = true;
			pending.setLength(0);
			return filterCitations(text.substring(0, sourceStart)).stripTrailing();
		}
		int keep = 0;
		for (String marker : new String[]{CONTROL_MARKERS[0], CONTROL_MARKERS[1], SOURCE_HEADINGS[0], SOURCE_HEADINGS[1]}) {
			for (int length = 1; length < marker.length(); length++) {
				if (text.endsWith(marker.substring(0, length))) keep = Math.max(keep, length);
			}
		}
		var citationPrefix = CITATION_PREFIX.matcher(text);
		if (citationPrefix.find()) keep = Math.max(keep, text.length() - citationPrefix.start());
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
		return filterCitations(text.substring(0, readyLength));
	}

	private String filterCitations(String text) {
		return CITATION.matcher(text).replaceAll(match -> {
			int number = Integer.parseInt(match.group(1));
			return validCitation.test(number) ? "[" + number + "]" : "";
		});
	}

	private String finish() {
		if (sourceListStarted) return "";
		String remaining = pending.toString();
		pending.setLength(0);
		return filterCitations(remaining);
	}
}
