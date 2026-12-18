package com.nex.nexmart.service.ai.intent;

import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.model.vo.checkinPoint.PointsRedemptionVO.Option;
import com.nex.nexmart.service.ai.AiPointsMallService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
@RequiredArgsConstructor
public class PointsMallIntentHandler implements AiIntentHandler {
	private static final int DISPLAY_LIMIT = 8;

	private final AiPointsMallService pointsMallService;

	@Override
	public String intent() {
		return "query_points_mall";
	}

	@Override
	public String handle(IntentResult intentResult, Long userId) {
		return handle(intentResult, userId, null);
	}

	@Override
	public String handle(IntentResult intentResult, Long userId, String question) {
		return format(pointsMallService.advise(userId, null, question));
	}

	public String queryFacts(Long userId, String keyword) {
		return format(pointsMallService.adviseFromFacts(userId, keyword));
	}

	private String format(AiPointsMallService.Advice advice) {
		StringBuilder answer = new StringBuilder("你当前有 ").append(advice.balance()).append(" 积分。");
		for (Option option : advice.options().stream().limit(DISPLAY_LIMIT).toList()) {
			answer.append("\n- ").append(option.couponName()).append(" · 需要 ").append(option.pointsCost()).append(" 积分");
			if (option.redeemable()) answer.append(" · 当前可兑换");
			if (option.missingPoints() > 0) answer.append(" · 还差 ").append(option.missingPoints()).append(" 积分");
			if (StringUtils.hasText(option.couponBlocker())) answer.append(" · ").append(option.couponBlocker());
		}
		if (advice.options().size() > DISPLAY_LIMIT) {
			answer.append("\n共 ").append(advice.options().size()).append(" 项，其余可在积分商城查看。");
		}
		if (StringUtils.hasText(advice.notice())) answer.append("\n").append(advice.notice());
		return answer.toString();
	}
}
