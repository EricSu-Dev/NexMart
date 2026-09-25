package com.nex.nexmart.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AiAnswerFormatterTest {
	@Test
	void keepsLastSourceListAndHidesInternalPathInLegacyHistory() {
		String old = "可以取消。[1] 参考来源：[1] 支付与订单超时（rag/nexmart-rules.md#支付与订单超时）"
				+ " 参考来源：[1] 支付与订单超时（rag/nexmart-rules.md#支付与订单超时）[DONE]";

		assertEquals("可以取消。[1]\n\n参考来源：[1] 支付与订单超时",
				AiAnswerFormatter.cleanHistory(old));
	}
}
