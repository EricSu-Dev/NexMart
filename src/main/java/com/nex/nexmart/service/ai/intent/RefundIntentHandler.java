package com.nex.nexmart.service.ai.intent;

import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.service.ai.AiRefundContextService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class RefundIntentHandler implements AiIntentHandler {
	private final AiRefundContextService refundContextService;

	@Override
	public String intent() {
		return "query_refund";
	}

	@Override
	public String handle(IntentResult intentResult, Long userId) {
		return refundContextService.queryMyRefunds(userId, intentResult.getRefundId());
	}
}
