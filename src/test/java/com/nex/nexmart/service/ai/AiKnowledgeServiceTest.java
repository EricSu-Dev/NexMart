package com.nex.nexmart.service.ai;

import com.nex.nexmart.mapper.base.AiKnowledgeMapper;
import com.nex.nexmart.model.entity.ai.AiKnowledge;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AiKnowledgeServiceTest {
	@Test
	void matchingTagOutranksUnrelatedSharedCharacters() {
		AiKnowledgeMapper mapper = mock(AiKnowledgeMapper.class);
		AiKnowledge refund = knowledge("退款规则", "退款后如何处理", "退款,售后");
		AiKnowledge account = knowledge("账号说明", "用户可以申请修改账号", "账号,资料");
		when(mapper.selectList(any())).thenReturn(List.of(account, refund));

		String result = new AiKnowledgeService(mapper).retrieveKnowledge("怎么申请退款？");
		assertTrue(result.startsWith("- 退款规则"));
		assertFalse(result.contains("账号说明"));
	}

	private AiKnowledge knowledge(String title, String content, String tags) {
		AiKnowledge item = new AiKnowledge();
		item.setTitle(title);
		item.setContent(content);
		item.setTags(tags);
		return item;
	}
}
