package com.nex.nexmart.config;

import com.nex.nexmart.service.ai.AiObservability;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.openai.autoconfigure.OpenAIAutoConfigurationUtil;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatProperties;
import org.springframework.ai.model.openai.autoconfigure.OpenAiConnectionProperties;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.client.reactive.JdkClientHttpConnector;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

import java.net.http.HttpClient;
import java.time.Duration;

@Configuration
public class AiConfig {

	@Bean
	public ChatClient chatClient(ChatClient.Builder builder,
	                             @Value("${spring.ai.openai.read-timeout:30000}") int readTimeoutMillis,
	                             AiObservability observability) {
		return buildChatClient(builder, readTimeoutMillis, observability);
	}

	public ChatClient chatClient(ChatClient.Builder builder, int readTimeoutMillis) {
		return buildChatClient(builder, readTimeoutMillis, AiObservability.logging());
	}

	private ChatClient buildChatClient(ChatClient.Builder builder, int readTimeoutMillis, AiObservability observability) {
		return builder.defaultAdvisors(new AiModelCallAdvisor(Duration.ofMillis(readTimeoutMillis), observability)).build();
	}

	// 只替换聊天模型使用的传输层，保留 Spring AI 的模型选项、凭据解析和同步重试配置。
	@Bean
	@ConditionalOnProperty(name = "spring.ai.model.chat", havingValue = "openai", matchIfMissing = true)
	public OpenAiApi openAiApi(OpenAiConnectionProperties connection, OpenAiChatProperties chat,
	                          ObjectProvider<RestClient.Builder> restBuilders,
	                          ObjectProvider<WebClient.Builder> webBuilders,
	                          ResponseErrorHandler errorHandler,
	                          @Value("${spring.ai.openai.connect-timeout:10000}") int connectTimeoutMillis,
	                          @Value("${spring.ai.openai.read-timeout:30000}") int readTimeoutMillis) {
		var resolved = OpenAIAutoConfigurationUtil.resolveConnectionProperties(connection, chat, "chat");
		var connectTimeout = Duration.ofMillis(connectTimeoutMillis);
		var requestFactory = new SimpleClientHttpRequestFactory();
		requestFactory.setConnectTimeout(connectTimeout);
		requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMillis));
		var connector = new JdkClientHttpConnector(HttpClient.newBuilder().connectTimeout(connectTimeout).build());
		return OpenAiApi.builder().baseUrl(resolved.baseUrl()).apiKey(resolved.apiKey()).headers(resolved.headers())
				.completionsPath(chat.getCompletionsPath())
				.restClientBuilder(restBuilders.getIfAvailable(RestClient::builder).clone().requestFactory(requestFactory))
				.webClientBuilder(webBuilders.getIfAvailable(WebClient::builder).clone().clientConnector(connector))
				.responseErrorHandler(errorHandler).build();
	}
}
