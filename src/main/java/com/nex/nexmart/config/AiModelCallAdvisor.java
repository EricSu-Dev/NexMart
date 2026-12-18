package com.nex.nexmart.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.nex.nexmart.exception.IncompleteAiReplyException;
import com.nex.nexmart.service.ai.AiObservability;
import com.nex.nexmart.service.ai.AiStreamSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;

@Slf4j
final class AiModelCallAdvisor implements CallAdvisor, StreamAdvisor {
	private final Duration readTimeout;
	private final AiObservability observability;

	AiModelCallAdvisor(Duration readTimeout) {
		this(readTimeout, AiObservability.logging());
	}

	AiModelCallAdvisor(Duration readTimeout, AiObservability observability) {
		if (readTimeout == null || readTimeout.isNegative() || readTimeout.isZero()) {
			throw new IllegalArgumentException("AI read timeout must be positive");
		}
		this.readTimeout = readTimeout;
		this.observability = observability == null ? AiObservability.logging() : observability;
	}

	@Override
	public String getName() { return "AiModelCallAdvisor"; }

	@Override
	public int getOrder() { return Ordered.LOWEST_PRECEDENCE - 100; }

	@Override
	public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
		long started = System.nanoTime();
		try {
			ChatClientResponse response = chain.nextCall(request);
			observability.recordModelCall("sync", AiObservability.Result.SUCCESS, System.nanoTime() - started,
					AiObservability.usageOf(response == null ? null : response.chatResponse()));
			return response;
		} catch (RuntimeException error) {
			observability.recordModelCall("sync",
					timedOut(error) ? AiObservability.Result.TIMEOUT : AiObservability.Result.FAILURE,
					System.nanoTime() - started, AiObservability.UsageSnapshot.UNKNOWN);
			log.warn("AI model call failed, mode=sync, type={}", error.getClass().getSimpleName());
			throw error;
		}
	}

	@Override
	public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
		return Flux.defer(() -> {
			long started = System.nanoTime();
			var state = new StreamState();
			return Flux.defer(() -> chain.nextStream(request))
					.timeout(Mono.delay(readTimeout), response -> state.nextDeadline(response, readTimeout))
					.concatWith(Mono.defer(() -> state.completedRound() ? Mono.empty()
							: Mono.error(new IncompleteAiReplyException("AI stream did not complete with valid finish_reason and text"))))
					.onErrorMap(AiModelCallAdvisor::invalidModelFrame, error ->
							new IncompleteAiReplyException("AI stream returned an invalid frame", error))
					.doOnError(error -> {
						state.error = error;
						log.warn("AI model stream failed, phase={}, timeout={}, type={}",
								state.hasOutput ? "after_output" : "before_output", error instanceof TimeoutException,
								error.getClass().getSimpleName());
					})
					.doFinally(signal -> {
						if (signal == SignalType.CANCEL) log.debug("AI model stream cancelled");
						AiObservability.Result result;
						if (state.error != null) {
							result = timedOut(state.error)
									? AiObservability.Result.TIMEOUT : AiObservability.Result.FAILURE;
						} else if (state.completedRound()) {
							result = AiObservability.Result.SUCCESS;
						} else if (signal == SignalType.ON_ERROR) {
							result = AiObservability.Result.FAILURE;
						} else {
							result = AiObservability.Result.CANCELLED;
						}
						observability.recordModelCall("stream", result, System.nanoTime() - started, state.usage);
					});
		});
	}

	private static boolean timedOut(Throwable error) {
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (cause instanceof TimeoutException || cause instanceof SocketTimeoutException
					|| cause instanceof HttpTimeoutException) return true;
			if (cause.getCause() == cause) break;
		}
		return false;
	}

	private static boolean invalidModelFrame(Throwable error) {
		for (Throwable cause = error; cause != null; cause = cause.getCause()) {
			if (cause instanceof JsonProcessingException) return true;
		}
		return false;
	}

	private static final class StreamState {
		private long lastOutput = System.nanoTime();
		private boolean hasOutput;
		private String finishReason;
		private boolean hasToolCall;
		private final StringBuilder roundText = new StringBuilder();
		private AiObservability.UsageSnapshot usage = AiObservability.UsageSnapshot.UNKNOWN;
		private Throwable error;

		boolean completedRound() {
			if ("tool_calls".equalsIgnoreCase(finishReason)) return hasToolCall;
			return "stop".equalsIgnoreCase(finishReason) && !hasToolCall
					&& AiStreamSanitizer.hasAnswerText(roundText.toString());
		}

		private Mono<Long> nextDeadline(ChatClientResponse response, Duration timeout) {
			var snapshot = AiObservability.usageOf(response == null ? null : response.chatResponse());
			if (snapshot.known()) usage = snapshot;
			List<Generation> results = response.chatResponse() == null ? List.of() : response.chatResponse().getResults();
			if (results.stream().anyMatch(result -> StringUtils.hasText(result.getOutput().getText()))) {
				hasOutput = true;
				lastOutput = System.nanoTime();
			}
			for (Generation result : results) {
				String text = result.getOutput().getText();
				if (text != null) roundText.append(text);
				if (result.getOutput().hasToolCalls()) hasToolCall = true;
				String reason = result.getMetadata().getFinishReason();
				if (StringUtils.hasText(reason)) finishReason = reason;
			}
			// 空增量、角色帧和统计帧不能延长等待正文的期限。
			return Mono.delay(Duration.ofNanos(Math.max(0, timeout.toNanos() - (System.nanoTime() - lastOutput))));
		}
	}
}
