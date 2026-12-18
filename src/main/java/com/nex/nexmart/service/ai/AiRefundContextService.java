package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.mapper.base.ReturnOrderMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.model.entity.order.OrderItem;
import org.springframework.beans.factory.annotation.Autowired;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class AiRefundContextService {
	private static final int RECENT_LIMIT = 5;
	private static final DateTimeFormatter APPLICATION_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
	private static final Pattern CONTACT_DETAILS = Pattern.compile(
			"(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b|(?<!\\d)(?:\\+?86[ -]?)?1[3-9]\\d{9}(?!\\d)");

	private final ReturnOrderMapper returnOrderMapper;
	@Autowired
	private OrderItemMapper orderItemMapper;

	String findContext(Long userId, Long refundId) {
		ReturnOrder refund = returnOrderMapper.selectOne(new LambdaQueryWrapper<ReturnOrder>()
				.eq(ReturnOrder::getUserId, userId).eq(ReturnOrder::getId, refundId));
		return refund == null ? null : formatContext(refund);
	}

	public String queryMyRefunds(Long userId, Long refundId) {
		if (refundId != null) {
			String context = findContext(userId, refundId);
			return context == null ? "找不到该编号对应的本人退款，请核对退款编号或打开退款详情。" : context;
		}

		return queryRefunds(userId, null);
	}

	String queryRefunds(Long userId, Long orderId) {
		List<ReturnOrder> recent = returnOrderMapper.selectList(new LambdaQueryWrapper<ReturnOrder>()
				.eq(ReturnOrder::getUserId, userId)
				.eq(orderId != null, ReturnOrder::getOrderId, orderId)
				.orderByDesc(ReturnOrder::getCreatedAt, ReturnOrder::getId)
				.last("LIMIT " + (RECENT_LIMIT + 1)));
		if (recent.isEmpty()) return orderId == null ? "你的账号暂无退款申请记录。" : "当前订单暂无退款申请记录。";
		if (recent.size() == 1) return formatContext(recent.getFirst());

		var itemIds = recent.stream().map(ReturnOrder::getOrderItemId).filter(java.util.Objects::nonNull).distinct().toList();
		Map<Long, OrderItem> items = orderItemMapper == null || itemIds.isEmpty() ? Map.of()
				: orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
						.eq(orderId != null, OrderItem::getOrderId, orderId).in(OrderItem::getId, itemIds))
						.stream().collect(Collectors.toMap(OrderItem::getId, Function.identity()));
		StringBuilder choices = new StringBuilder("找到多笔退款申请，请回复想查看的退款编号。\n");
		for (ReturnOrder refund : recent.stream().limit(RECENT_LIMIT).toList()) {
			choices.append("\n- #").append(refund.getId());
			OrderItem item = refund.getOrderItemId() == null ? null : items.get(refund.getOrderItemId());
			if (item != null && StringUtils.hasText(item.getProductName())) choices.append(" · ").append(item.getProductName());
			if (refund.getCreatedAt() != null) choices.append(" · ").append(refund.getCreatedAt().format(APPLICATION_DATE));
			choices.append(" · ").append(statusDescription(refund.getStatus() == null ? -1 : refund.getStatus()));
		}
		choices.append("\n\n例如回复「退款编号 #").append(recent.getFirst().getId()).append("」。");
		if (recent.size() > RECENT_LIMIT) choices.append("这里展示最近 ").append(RECENT_LIMIT).append(" 笔，其余可在退款详情查看编号。");
		return choices.toString();
	}

	static String formatContext(ReturnOrder refund) {
		int status = refund.getStatus() == null ? -1 : refund.getStatus();
		StringBuilder context = new StringBuilder("【当前咨询退款】");
		if (refund.getId() != null) context.append("\n退款编号：#").append(refund.getId());
		context.append("\n退款状态：").append(statusDescription(status));
		if (refund.getExpectedRefundAmount() != null) {
			context.append("\n申请退款金额：").append(refund.getExpectedRefundAmount().toPlainString()).append(" 元");
		}
		if (status == ReturnOrderStatusConstant.APPROVED || status == ReturnOrderStatusConstant.REFUND_PROCESSING) {
			context.append("\n商家核定退款金额：").append(refund.getActualRefundAmount() == null
					? "未记录" : refund.getActualRefundAmount().toPlainString() + " 元");
		} else if (status == ReturnOrderStatusConstant.REFUNDED) {
			context.append("\n已退款金额：").append(refund.getActualRefundAmount() == null
					? "未记录" : refund.getActualRefundAmount().toPlainString() + " 元");
		}
		if (status == ReturnOrderStatusConstant.REJECTED) {
			context.append("\n商家填写的拒绝原因：").append(StringUtils.hasText(refund.getRejectReason())
					? limitedReason(refund.getRejectReason()) : "未记录");
		}
		return context.append("\n当前可做：").append(nextStep(status)).toString();
	}

	private static String statusDescription(int status) {
		return switch (status) {
			case ReturnOrderStatusConstant.APPLYING -> "申请中，待商家审核";
			case ReturnOrderStatusConstant.APPROVED -> "商家审核通过，待发起退款";
			case ReturnOrderStatusConstant.REJECTED -> "商家已拒绝";
			case ReturnOrderStatusConstant.REFUND_PROCESSING -> "退款处理中";
			case ReturnOrderStatusConstant.REFUNDED -> "商城显示已完成退款";
			case ReturnOrderStatusConstant.CANCELED -> "申请已取消";
			default -> "未知";
		};
	}

	private static String nextStep(int status) {
		return switch (status) {
			case ReturnOrderStatusConstant.APPLYING -> "等待商家审核，如需撤回可在退款详情取消申请";
			case ReturnOrderStatusConstant.APPROVED -> "等待商家发起退款，发起前仍可在退款详情取消申请";
			case ReturnOrderStatusConstant.REJECTED -> "查看拒绝原因，有疑问可联系人工客服";
			case ReturnOrderStatusConstant.REFUND_PROCESSING -> "等待退款处理完成，到退款详情查看进度";
			case ReturnOrderStatusConstant.REFUNDED -> "到原支付渠道核对退款记录";
			case ReturnOrderStatusConstant.CANCELED -> "返回订单详情查看这件商品当前可用的售后操作";
			default -> "打开退款详情核对，或联系人工客服";
		};
	}

	private static String limitedReason(String reason) {
		String text = CONTACT_DETAILS.matcher(reason.strip()).replaceAll("[联系方式已省略]");
		int end = text.offsetByCodePoints(0, Math.min(text.codePointCount(0, text.length()), 240));
		return text.substring(0, end);
	}
}
