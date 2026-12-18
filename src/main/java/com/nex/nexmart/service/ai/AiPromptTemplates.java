package com.nex.nexmart.service.ai;

import org.springframework.ai.chat.prompt.PromptTemplate;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class AiPromptTemplates {
	private static final Pattern PARAMETER = Pattern.compile("[{]([a-zA-Z][a-zA-Z0-9]*)[}]");

	private AiPromptTemplates() {}

	static PromptTemplate preservingLineEndings(String template) {
		// 单次替换命名参数，模板和参数中的换行都不会转换成宿主系统格式。
		return PromptTemplate.builder().template(template).renderer((source, variables) ->
				PARAMETER.matcher(source).replaceAll(parameter -> {
					String name = parameter.group(1);
					if (!variables.containsKey(name)) throw new IllegalArgumentException("缺少 AI 提示词参数：" + name);
					return Matcher.quoteReplacement(String.valueOf(variables.get(name)));
				})).build();
	}
}
