package com.nex.nexmart.service.ai;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.Ordered;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

/** 工具轮的前导正文尚未核实，不能进入用户回复或下一轮模型上下文。 */
final class AiToolRoundAdvisor implements StreamAdvisor {
	static final AiToolRoundAdvisor INSTANCE = new AiToolRoundAdvisor();

	private AiToolRoundAdvisor() {}

	@Override public String getName() { return "AiToolRoundAdvisor"; }

	// ToolCallAdvisor (+50) 每次重入此 Advisor；AiModelCallAdvisor (+100) 校验单轮是否完整完成。
	@Override public int getOrder() { return Ordered.HIGHEST_PRECEDENCE + 75; }

	@Override
	public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
		// 只暂存这一次模型请求的帧。单轮失败或取消时 Reactor 会丢弃暂存帧。
		return chain.nextStream(request).collectList().flatMapMany(frames -> {
			boolean toolRound = frames.stream().map(ChatClientResponse::chatResponse)
					.anyMatch(response -> response != null && response.hasToolCalls());
			var replay = Flux.fromIterable(frames);
			return toolRound ? replay.map(AiToolRoundAdvisor::withoutText) : replay;
		});
	}

	private static ChatClientResponse withoutText(ChatClientResponse frame) {
		var response = frame.chatResponse();
		if (response == null || response.getResults().stream().noneMatch(result ->
				StringUtils.hasLength(result.getOutput().getText()))) return frame;

		var generations = response.getResults().stream().map(result -> {
			var original = result.getOutput();
			var message = AssistantMessage.builder().content("").properties(original.getMetadata())
					.toolCalls(original.getToolCalls()).media(original.getMedia()).build();
			return new Generation(message, result.getMetadata());
		}).toList();
		return frame.mutate().chatResponse(new ChatResponse(generations, response.getMetadata())).build();
	}
}
