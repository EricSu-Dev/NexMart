package com.nex.nexmart.service.ai.intent;

import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.model.vo.coupon.CouponListVO;
import com.nex.nexmart.service.intf.coupon.CouponService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;

@Component
@RequiredArgsConstructor
public class ClaimableCouponsIntentHandler implements AiIntentHandler {
	private static final int DISPLAY_LIMIT = 8;
	private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

	private final CouponService couponService;

	@Override
	public String intent() {
		return "query_claimable_coupons";
	}

	@Override
	public String handle(IntentResult intentResult, Long userId) {
		var coupons = couponService.getAvailableCoupons(userId, null).stream()
				.filter(coupon -> Boolean.TRUE.equals(coupon.getReceivable()))
				.sorted(Comparator.comparing(CouponListVO::getReceiveEnd, Comparator.nullsLast(Comparator.naturalOrder())))
				.toList();
		if (coupons.isEmpty()) return "领券中心目前没有你可以领取的优惠券。";

		StringBuilder answer = new StringBuilder("你现在可以在领券中心领取 ")
				.append(coupons.size()).append(" 种优惠券。");
		for (CouponListVO coupon : coupons.stream().limit(DISPLAY_LIMIT).toList()) {
			answer.append("\n- ").append(coupon.getName()).append(" · ").append(terms(coupon));
			if (StringUtils.hasText(coupon.getScopeDesc())) answer.append(" · ").append(coupon.getScopeDesc());
			if (StringUtils.hasText(coupon.getScopeName())) answer.append("「").append(coupon.getScopeName()).append("」");
			if (coupon.getReceiveEnd() != null) answer.append(" · ").append(coupon.getReceiveEnd().format(DATE_TIME)).append(" 截止领取");
			if (coupon.getValidDays() != null) answer.append(" · 领后 ").append(coupon.getValidDays()).append(" 天内有效");
		}
		if (coupons.size() > DISPLAY_LIMIT) answer.append("\n这里列出最先截止领取的 ").append(DISPLAY_LIMIT).append(" 种。");
		return answer.append("\n可以前往领券中心领取。").toString();
	}

	private static String terms(CouponListVO coupon) {
		if (Integer.valueOf(2).equals(coupon.getDiscountType()) && coupon.getDiscountRate() != null) {
			return amount(coupon.getDiscountRate().multiply(BigDecimal.TEN)) + " 折";
		}
		if (coupon.getDiscountAmount() == null) return "优惠条件以领券中心为准";
		String discount = "减 " + amount(coupon.getDiscountAmount()) + " 元";
		if (coupon.getMinAmount() != null && coupon.getMinAmount().signum() > 0) {
			return "满 " + amount(coupon.getMinAmount()) + " 元" + discount;
		}
		return "无门槛" + discount;
	}

	private static String amount(BigDecimal amount) {
		return amount.stripTrailingZeros().toPlainString();
	}
}
