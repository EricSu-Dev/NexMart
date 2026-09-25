package com.nex.nexmart.service.ai;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Normalizes replies saved by older versions for display and conversation context. */
public final class AiAnswerFormatter {
	private static final Pattern SOURCE_HEADING = Pattern.compile("参考来源[:：]");
	private static final Pattern INTERNAL_PATH = Pattern.compile("[（(]rag/[^）)\\r\\n]*[）)]");

	private AiAnswerFormatter() {}

	public static String cleanHistory(String answer) {
		if (answer == null) return null;
		String cleaned = answer.replace("[DONE]", "");
		Matcher matcher = SOURCE_HEADING.matcher(cleaned);
		int first = -1;
		int last = -1;
		while (matcher.find()) {
			if (first < 0) first = matcher.start();
			last = matcher.start();
		}
		if (first >= 0 && last > first) {
			cleaned = cleaned.substring(0, first).stripTrailing() + "\n\n" + cleaned.substring(last);
		}
		return INTERNAL_PATH.matcher(cleaned).replaceAll("").stripTrailing();
	}
}
