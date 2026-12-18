package com.nex.nexmart.service.impl.order;

import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.order.Payment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class OrderRefundAmounts {
	private OrderRefundAmounts() {}

	public static Map<Long, BigDecimal> limits(List<OrderItem> items, Payment payment) {
		if (payment == null || !Integer.valueOf(1).equals(payment.getStatus()) || payment.getAmount() == null) {
			return Map.of();
		}
		BigDecimal remaining = payment.getAmount().subtract(zeroIfMissing(payment.getRefundedAmount()))
				.max(BigDecimal.ZERO);
		BigDecimal total = items.stream().map(OrderRefundAmounts::lineAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
		if (remaining.signum() == 0 || total.signum() == 0) return Map.of();
		BigDecimal paid = payment.getAmount().min(total).max(BigDecimal.ZERO);
		Map<Long, BigDecimal> limits = new HashMap<>();
		BigDecimal cumulative = BigDecimal.ZERO;
		BigDecimal previousShare = BigDecimal.ZERO;
		for (OrderItem item : items.stream().sorted(Comparator.comparing(OrderItem::getId)).toList()) {
			cumulative = cumulative.add(lineAmount(item));
			// 按商品优惠后的金额分摊整单实付，累计取整使各项金额之和精确到分。
			BigDecimal share = paid.multiply(cumulative).divide(total, 2, RoundingMode.DOWN);
			limits.put(item.getId(), share.subtract(previousShare).min(remaining));
			previousShare = share;
		}
		return limits;
	}

	static void requireAmount(BigDecimal amount, BigDecimal limit) {
		if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 2) {
			throw new BusinessException("请输入大于 0 且最多两位小数的退款金额");
		}
		if (amount.compareTo(limit) > 0) {
			throw new BusinessException("退款金额不能超过当前可退上限 ¥" + limit.toPlainString());
		}
	}

	static BigDecimal lineAmount(OrderItem item) {
		if (item.getSeckillPrice() != null) {
			return item.getSeckillPrice().multiply(BigDecimal.valueOf(item.getQuantity()));
		}
		BigDecimal unitPrice = item.getPromotionalPrice() == null ? item.getPrice() : item.getPromotionalPrice();
		return unitPrice.multiply(BigDecimal.valueOf(item.getQuantity())).subtract(zeroIfMissing(item.getCouponDiscount()))
				.max(BigDecimal.ZERO);
	}

	private static BigDecimal zeroIfMissing(BigDecimal amount) {
		return amount == null ? BigDecimal.ZERO : amount;
	}
}
