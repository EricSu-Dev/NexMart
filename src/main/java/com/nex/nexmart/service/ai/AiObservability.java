package com.nex.nexmart.service.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * 轻量 AI 可观测性：只记录固定枚举、后端工具名和单调时钟耗时，不记录任何用户原文或业务数据。
 *
 * <p>默认输出固定字段的完成日志，可直接按字段聚合，例如：
 * <pre>
 * grep 'AI_OBS' app.log | awk '{for(i=1;i&lt;=NF;i++){if($i~/^event=/)e=$i;if($i~/^result=/)r=$i} c[e" "r]++} END{for(k in c)print k,c[k]}'
 * grep 'AI_OBS event=model_call' app.log | grep -v 'total_tokens=unknown' |
 *   awk '{for(i=1;i&lt;=NF;i++){split($i,a,"=");v[a[1]]=a[2]} t+=v["total_tokens"]} END{print "total_tokens="t}'
 * </pre>
 */
@Component
public class AiObservability {
	private static final Logger log = LoggerFactory.getLogger(AiObservability.class);

	public enum Result { SUCCESS, FAILURE, CANCELLED, TIMEOUT }

	public record UsageSnapshot(Integer promptTokens, Integer completionTokens, Integer totalTokens) {
		public static final UsageSnapshot UNKNOWN = new UsageSnapshot(null, null, null);

		public boolean known() {
			return promptTokens != null && completionTokens != null && totalTokens != null;
		}
	}

	public record Event(String type, String mode, String tool, Result result, long durationNanos, UsageSnapshot usage) {
		public String line() {
			var line = new StringBuilder("event=").append(type);
			if (mode != null) line.append(" mode=").append(mode);
			if (tool != null) line.append(" tool=").append(tool);
			line.append(" result=").append(result.name().toLowerCase(Locale.ROOT));
			line.append(" duration_ms=").append(TimeUnit.NANOSECONDS.toMillis(Math.max(0, durationNanos)));
			if ("model_call".equals(type)) {
				var tokens = usage == null ? UsageSnapshot.UNKNOWN : usage;
				line.append(" prompt_tokens=").append(tokens.known() ? tokens.promptTokens() : "unknown");
				line.append(" completion_tokens=").append(tokens.known() ? tokens.completionTokens() : "unknown");
				line.append(" total_tokens=").append(tokens.known() ? tokens.totalTokens() : "unknown");
			}
			return line.toString();
		}

		@Override
		public String toString() {
			return line();
		}
	}

	@FunctionalInterface
	public interface Sink {
		void accept(Event event);
	}

	private final Sink sink;

	@Autowired
	public AiObservability() {
		this(AiObservability::logEvent);
	}

	public AiObservability(Sink sink) {
		this.sink = Objects.requireNonNull(sink);
	}

	public static AiObservability logging() {
		return new AiObservability();
	}

	public void recordAssistantRequest(Result result, long durationNanos) {
		emit(new Event("assistant_request", null, null, result, durationNanos, UsageSnapshot.UNKNOWN));
	}

	public void recordModelCall(String mode, Result result, long durationNanos, UsageSnapshot usage) {
		emit(new Event("model_call", mode, null, result, durationNanos,
				usage == null ? UsageSnapshot.UNKNOWN : usage));
	}

	public void recordToolCall(String tool, Result result, long durationNanos) {
		emit(new Event("tool_call", null, tool, result, durationNanos, UsageSnapshot.UNKNOWN));
	}

	private void emit(Event event) {
		try {
			sink.accept(event);
		} catch (RuntimeException error) {
			log.warn("AI observability sink failed, event={}, type={}", event.type(), error.getClass().getSimpleName());
		}
	}

	private static void logEvent(Event event) {
		log.info("AI_OBS {}", event.line());
	}

	/** 读取一轮模型元数据中的 usage；缺失或空用量返回未知，不伪造 0。 */
	public static UsageSnapshot usageOf(ChatResponse response) {
		try {
			if (response == null || response.getMetadata() == null) return UsageSnapshot.UNKNOWN;
			Usage usage = response.getMetadata().getUsage();
			if (usage == null || usage instanceof EmptyUsage) return UsageSnapshot.UNKNOWN;
			Integer prompt = usage.getPromptTokens();
			Integer completion = usage.getCompletionTokens();
			Integer total = usage.getTotalTokens();
			if (prompt == null || completion == null || total == null) return UsageSnapshot.UNKNOWN;
			if (prompt <= 0 && completion <= 0 && total <= 0) return UsageSnapshot.UNKNOWN;
			return new UsageSnapshot(prompt, completion, total);
		} catch (RuntimeException error) {
			return UsageSnapshot.UNKNOWN;
		}
	}
}
