package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import io.modelcontextprotocol.json.schema.jackson.DefaultJsonSchemaValidator;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** 同步结构化请求的格式提示、校验和围栏兼容。 */
final class AiStructuredOutput implements CallAdvisor {
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final ObjectReader TREE = JSON.readerFor(JsonNode.class)
			.with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
	private static final Pattern FENCE = Pattern.compile("(?s)^\u0060\u0060\u0060(?:json)?\\s*(.*?)\\s*\u0060\u0060\u0060$");
	private static final String INVALID_OBJECT = "[]";
	private final String format;
	private final Map<String, Object> schema;
	private final DefaultJsonSchemaValidator validator = new DefaultJsonSchemaValidator(JSON);
	private final StructuredOutputValidationAdvisor validation;

	AiStructuredOutput(Class<?> outputType) {
		// BeanOutputConverter 1.1.8 会把所有字段标为必填。这里使用与校验 Advisor 相同的生成器。
		String jsonSchema = JsonSchemaGenerator.generateForType(outputType);
		format = "请输出符合以下 JSON Schema 的 JSON 对象，省略可选且无需返回的字段。\n" + jsonSchema;
		try {
			schema = JSON.readValue(jsonSchema, new TypeReference<>() {});
		} catch (JsonProcessingException e) {
			throw new IllegalArgumentException("Invalid structured output schema", e);
		}
		validation = StructuredOutputValidationAdvisor.builder().outputType(outputType)
				.advisorOrder(0).maxRepeatAttempts(1).build();
	}

	JsonNode call(ChatClient client, String system, String user) throws JsonProcessingException {
		return call(client, system, user, true);
	}

	JsonNode callOnce(ChatClient client, String system, String user) throws JsonProcessingException {
		return call(client, system, user, false);
	}

	private JsonNode call(ChatClient client, String system, String user, boolean correctFormat)
			throws JsonProcessingException {
		var prompt = client.prompt().messages(new SystemMessage(system + "\n\n" + format), new UserMessage(user));
		String reply = (correctFormat ? prompt.advisors(validation, this) : prompt.advisors(this)).call().content();
		// 1.1.8 在耗尽纠正次数后仍返回最后的响应。
		return reply == null || INVALID_OBJECT.equals(reply) ? null : TREE.readTree(reply);
	}

	@Override
	public String getName() {
		return "StructuredJsonResponse";
	}

	@Override
	public int getOrder() {
		return 1;
	}

	@Override
	public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
		ChatClientResponse response = chain.nextCall(request);
		var model = response.chatResponse();
		if (model == null || model.getResult() == null) return response;
		var result = model.getResult();
		String text = result.getOutput().getText();
		boolean hasToolCalls = model.hasToolCalls();
		String json = hasToolCalls ? INVALID_OBJECT : validatedJson(text);
		if (!hasToolCalls && json.equals(text)) return response;
		var generation = new Generation(new AssistantMessage(json), result.getMetadata());
		var normalized = new ChatResponse(List.of(generation), model.getMetadata());
		return new ChatClientResponse(normalized, response.context());
	}

	private String validatedJson(String text) {
		if (text != null) {
			var fenced = FENCE.matcher(text.strip());
			try {
				String json = fenced.matches() ? fenced.group(1) : text;
				JsonNode tree = TREE.readTree(json);
				if (tree != null && tree.isObject() && validator.validate(schema, tree).valid()) {
					return json;
				}
			} catch (JsonProcessingException e) {
				// 校验 Advisor 只需要知道格式不符。
			}
		}
		// 固定占位避免框架把原文或未知字段名写进日志和纠正提示。
		return INVALID_OBJECT;
	}
}
