package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import org.springframework.ai.chat.client.advisor.ToolCallAdvisor;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.core.Ordered;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/** One request owns all counters, results and progress delivery. */
final class AiToolTurn {
	private static final int MAX_ROUNDS = 3;
	private static final int MAX_CALLS = 8;
	private static final int TOOL_ROUND_SECONDS = 8;
	private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
	private static final ToolCallingManager FRAMEWORK_MANAGER = ToolCallingManager.builder().build();

	private final Consumer<AiChatService.ToolStatus> status;
	private final AiObservability observability;
	private final Map<CallKey, String> results = new LinkedHashMap<>();
	private final Map<String, ToolInvocation> active = new LinkedHashMap<>();
	private final List<String> verifiedFacts = new ArrayList<>();
	private final List<RagHit> hits = new ArrayList<>();
	private final LinkedHashSet<String> ruleNotices = new LinkedHashSet<>();
	private int rounds;
	private int calls;
	private int nextId;
	private boolean closed;
	private FutureTask<?> activeRound;
	private Runnable saveAssociation = () -> {};

	AiToolTurn(Consumer<AiChatService.ToolStatus> status) {
		this(status, AiObservability.logging());
	}

	AiToolTurn(Consumer<AiChatService.ToolStatus> status, AiObservability observability) {
		this.status = status;
		this.observability = observability == null ? AiObservability.logging() : observability;
	}

	ToolCallAdvisor advisor() {
		return ToolCallAdvisor.builder().advisorOrder(Ordered.HIGHEST_PRECEDENCE + 50)
				.suppressToolCallStreaming().toolCallingManager(new ToolCallingManager() {
					@Override public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
						return FRAMEWORK_MANAGER.resolveToolDefinitions(options);
					}
					@Override public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
						return executeRound(prompt, response);
					}
				}).build();
	}

	private ToolExecutionResult executeRound(Prompt prompt, ChatResponse response) {
		int size = response.getResult().getOutput().getToolCalls().size();

		// A 的读取超时覆盖单个模型请求，业务查询另有每轮等待上限。
		var work = new FutureTask<>(() -> FRAMEWORK_MANAGER.executeToolCalls(prompt, response));
		synchronized (this) {
			if (closed || ++rounds > MAX_ROUNDS || size > MAX_CALLS - calls) {
				throw new IllegalStateException("AI 工具调用达到本轮上限");
			}
			calls += size;
			activeRound = work;
		}
		Thread.startVirtualThread(work);
		try {
			return work.get(TOOL_ROUND_SECONDS, TimeUnit.SECONDS);
		} catch (TimeoutException e) {
			failActive();
			work.cancel(true);
			throw new IllegalStateException("AI 工具查询超时", e);
		} catch (InterruptedException e) {
			work.cancel(true);
			Thread.currentThread().interrupt();
			throw new IllegalStateException("AI 工具查询已取消", e);
		} catch (ExecutionException e) {
			throw new IllegalStateException("AI 工具调用失败", e.getCause());
		} finally {
			synchronized (this) {
				if (activeRound == work) activeRound = null;
			}
		}
	}

	<T> ToolCallback tool(String name, String label, String description, Class<T> type, Function<T, String> query) {
		return new ToolCallback() {
			private final ToolDefinition definition = ToolDefinition.builder().name(name).description(description)
					.inputSchema(JsonSchemaGenerator.generateForType(type)).build();
			@Override public ToolDefinition getToolDefinition() { return definition; }
			@Override public String call(String input) {
				try {
					JsonNode parameters = JSON.readTree(input == null || input.isBlank() ? "{}" : input);
					if (parameters == null || !parameters.isObject()) return "查询参数格式无效。";
					T args = JSON.treeToValue(parameters, type);
					return run(new CallKey(name, parameters), label, () -> query.apply(args));
				} catch (com.fasterxml.jackson.core.JsonProcessingException e) {
					return "查询参数格式无效。";
				}
			}
		};
	}

	private String run(CallKey key, String label, java.util.function.Supplier<String> query) {
		String id;
		ToolInvocation invocation;
		synchronized (this) {
			if (closed) return "本轮查询已结束。";
			if (results.containsKey(key)) return results.get(key);
			id = "c" + ++nextId;
			invocation = new ToolInvocation(key.name(), label, System.nanoTime());
			active.put(id, invocation);
			status.accept(new AiChatService.ToolStatus(id, label, "running"));
			if (closed) {
				active.remove(id);
				return "本轮查询已结束。";
			}
		}
		String result;
		boolean success = false;
		try {
			result = java.util.Objects.requireNonNullElse(query.get(), "查询完成，暂无结果。");
			success = true;
		} catch (RuntimeException e) {
			result = label + "暂时失败，请稍后重试或到对应页面核实。";
		}
		invocation.finish(success ? AiObservability.Result.SUCCESS : AiObservability.Result.FAILURE);
		synchronized (this) {
			if (!closed && active.remove(id) != null) {
				results.put(key, result);
				if (success && !"shop_rules".equals(key.name())) verifiedFacts.add(result);
				status.accept(new AiChatService.ToolStatus(id, label, success ? "success" : "error"));
			}
		}
		return result;
	}

	private synchronized void failActive() {
		active.forEach((id, invocation) -> {
			invocation.finish(AiObservability.Result.TIMEOUT);
			status.accept(new AiChatService.ToolStatus(id, invocation.label(), "error"));
		});
		close();
	}

	synchronized void close() {
		closed = true;
		if (activeRound != null) activeRound.cancel(true);
		active.values().forEach(invocation -> invocation.finish(AiObservability.Result.CANCELLED));
		active.clear();
	}

	private final class ToolInvocation {
		private final String toolName;
		private final String label;
		private final long startedNanos;
		private final AtomicBoolean recorded = new AtomicBoolean();

		private ToolInvocation(String toolName, String label, long startedNanos) {
			this.toolName = toolName;
			this.label = label;
			this.startedNanos = startedNanos;
		}

		String label() {
			return label;
		}

		void finish(AiObservability.Result result) {
			if (recorded.compareAndSet(false, true)) {
				observability.recordToolCall(toolName, result, System.nanoTime() - startedNanos);
			}
		}
	}

	synchronized List<RagHit> hits() { return List.copyOf(hits); }
	synchronized boolean hasCitation(int number) { return number >= 1 && number <= hits.size(); }

	synchronized String rulesResult(RagSearchResult result) {
		if (result.hits().isEmpty()) {
			ruleNotices.add(result.notice());
			return result.notice();
		}
		return numberRules(result.hits());
	}

	private String numberRules(List<RagHit> newHits) {
		StringBuilder text = new StringBuilder();
		var included = new LinkedHashSet<Integer>();
		for (RagHit hit : newHits) {
			int index = 0;
			while (index < hits.size() && !hits.get(index).chunk().sourceKey().equals(hit.chunk().sourceKey())) index++;
			if (index == hits.size()) hits.add(hit);
			if (included.add(index)) {
				var chunk = hits.get(index).chunk();
				text.append('[').append(index + 1).append("] ").append(chunk.title())
						.append("：").append(chunk.content()).append('\n');
			}
		}
		return text.toString().stripTrailing();
	}

	synchronized List<String> ruleNotices() { return List.copyOf(ruleNotices); }
	synchronized boolean hasRulesWithoutEvidence() {
		return !ruleNotices.isEmpty() && hits.isEmpty();
	}

	synchronized List<String> verifiedFacts() {
		var facts = new ArrayList<>(verifiedFacts);
		if (!hits.isEmpty()) facts.add(numberRules(List.copyOf(hits)));
		facts.addAll(ruleNotices);
		return List.copyOf(facts);
	}
	synchronized boolean usedTools() { return calls > 0; }
	synchronized void rememberAssociation(Runnable update) { if (!closed) saveAssociation = update; }
	void saveAssociation() {
		Runnable update;
		synchronized (this) { update = saveAssociation; }
		update.run();
	}

	private record CallKey(String name, JsonNode arguments) {}
}
