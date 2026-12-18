package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.PaymentMapper;
import com.nex.nexmart.mapper.base.ReturnOrderMapper;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.order.Payment;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AiRefundEligibilityServiceTest {
	@Test
	void explainsCurrentRefundLimitAndExistingApplication() {
		for (Class<?> entity : List.of(Order.class, OrderItem.class, Payment.class, ReturnOrder.class)) {
			TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), entity.getName()), entity);
		}
		Order order = new Order();
		order.setId(14L);
		order.setStatus(4);
		order.setCompleteTime(LocalDateTime.now().minusDays(1));
		OrderItem first = item(1L, "耳机");
		OrderItem second = item(2L, "键盘");
		Payment payment = new Payment();
		payment.setAmount(new BigDecimal("180.00"));
		payment.setStatus(1);
		var service = new AiRefundEligibilityService(
				mapper(OrderMapper.class, order), mapper(OrderItemMapper.class, List.of(first, second)),
				mapper(ReturnOrderMapper.class, List.of(ReturnOrder.builder().orderItemId(2L)
						.status(ReturnOrderStatusConstant.APPLYING).build())), mapper(PaymentMapper.class, payment));
		String result = service.describe(7L, 14L);
		assertTrue(result.contains("耳机：可以申请，最多可退 90.00 元"));
		assertTrue(result.contains("键盘：已有售后记录"));
		order.setCompleteTime(LocalDateTime.now().minusDays(8));
		assertTrue(service.describe(7L, 14L).contains("超过七天"));
	}

	private static OrderItem item(long id, String name) {
		OrderItem item = new OrderItem();
		item.setId(id);
		item.setProductName(name);
		item.setPrice(new BigDecimal("100"));
		item.setQuantity(1);
		return item;
	}

	private static <T> T mapper(Class<T> type, Object result) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
				(proxy, method, arguments) -> result));
	}
}
