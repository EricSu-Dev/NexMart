package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.common.constant.OrderStatusConstants;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.PaymentMapper;
import com.nex.nexmart.mapper.base.ReturnOrderMapper;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.order.Payment;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import com.nex.nexmart.service.impl.order.OrderRefundAmounts;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class AiRefundEligibilityService {
	private final OrderMapper orders;
	private final OrderItemMapper items;
	private final ReturnOrderMapper returns;
	private final PaymentMapper payments;

	public String describe(Long userId, Long orderId) {
		Order order = orders.selectOne(new LambdaQueryWrapper<Order>().eq(Order::getId, orderId).eq(Order::getUserId, userId));
		if (order == null) return "找不到该订单。";
		if (!Objects.equals(order.getStatus(), OrderStatusConstants.COMPLETED)) return "该订单尚未完成，当前不能申请退货退款。";
		if (order.getCompleteTime() == null) return "订单完成时间未记录，暂时无法判断售后期限，请联系人工客服。";
		LocalDateTime deadline = order.getCompleteTime().plusDays(7);
		if (LocalDateTime.now().isAfter(deadline)) return "该订单已超过七天售后期限，当前不能申请退货退款。";
		var orderItems = items.selectList(new LambdaQueryWrapper<OrderItem>().eq(OrderItem::getOrderId, orderId).orderByAsc(OrderItem::getId));
		var history = returns.selectList(new LambdaQueryWrapper<ReturnOrder>().eq(ReturnOrder::getOrderId, orderId).eq(ReturnOrder::getUserId, userId));
		Set<Long> applied = history.stream().filter(r -> !Objects.equals(r.getStatus(), ReturnOrderStatusConstant.CANCELED))
				.map(ReturnOrder::getOrderItemId).collect(Collectors.toSet());
		Payment payment = payments.selectOne(new LambdaQueryWrapper<Payment>().eq(Payment::getOrderId, orderId));
		Map<Long, BigDecimal> limits = OrderRefundAmounts.limits(orderItems, payment);
		StringBuilder result = new StringBuilder("售后截止时间：").append(deadline).append("。商品申请情况：");
		for (OrderItem item : orderItems) {
			BigDecimal limit = limits.getOrDefault(item.getId(), BigDecimal.ZERO);
			result.append("\n- ").append(item.getProductName()).append("：");
			if (applied.contains(item.getId())) result.append("已有售后记录，无法再次申请");
			else if (limit.signum() <= 0) result.append("当前没有可退金额");
			else result.append("可以申请，最多可退 ").append(limit.toPlainString()).append(" 元");
		}
		return result.toString();
	}
}
