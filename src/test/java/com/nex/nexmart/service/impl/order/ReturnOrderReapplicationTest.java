package com.nex.nexmart.service.impl.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.nex.nexmart.common.constant.OrderStatusConstants;
import com.nex.nexmart.common.constant.ReturnOrderStatusConstant;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.PaymentMapper;
import com.nex.nexmart.mapper.base.ReturnOrderMapper;
import com.nex.nexmart.model.dto.order.ReturnApplyDTO;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.order.Payment;
import com.nex.nexmart.model.entity.order.ReturnOrder;
import com.nex.nexmart.service.intf.order.OrderItemService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReturnOrderReapplicationTest {
	@Test
	void allowsASecondApplicationOnlyAfterWithdrawalAndWithinTheRefundLimit() {
		initializeMapping(Order.class);
		initializeMapping(OrderItem.class);
		initializeMapping(ReturnOrder.class);
		Order order = new Order();
		order.setId(14L);
		order.setUserId(7L);
		order.setStatus(OrderStatusConstants.COMPLETED);
		order.setCompleteTime(LocalDateTime.now().minusDays(1));
		OrderMapper orders = mapper(OrderMapper.class, (proxy, method, args) -> {
			assertEquals("selectOne", method.getName());
			var query = (LambdaQueryWrapper<?>) args[0];
			assertTrue(query.getSqlSegment().contains("FOR UPDATE"));
			assertEquals(Set.of(14L, 7L), Set.copyOf(query.getParamNameValuePairs().values()));
			return order;
		});
		Payment payment = new Payment();
		payment.setAmount(new BigDecimal("85.00"));
		payment.setStatus(1);
		PaymentMapper payments = mapper(PaymentMapper.class, (proxy, method, args) -> {
			assertEquals("selectForUpdateByOrderId", method.getName());
			assertEquals(14L, args[0]);
			return payment;
		});
		OrderItem item = new OrderItem();
		item.setId(32L);
		item.setOrderId(14L);
		item.setPrice(new BigDecimal("100.00"));
		item.setQuantity(1);
		OrderItemMapper itemMapper = mapper(OrderItemMapper.class, (proxy, method, args) -> {
			assertEquals("selectList", method.getName());
			return List.of(item);
		});
		OrderItemService items = mapper(OrderItemService.class, (proxy, method, args) -> switch (method.getName()) {
			case "getById" -> item;
			case "lambdaQuery" -> new LambdaQueryChainWrapper<>(itemMapper);
			default -> throw new AssertionError(method.getName());
		});
		List<ReturnOrder> applications = new ArrayList<>();
		applications.add(ReturnOrder.builder().id(1L).orderItemId(32L).status(ReturnOrderStatusConstant.CANCELED).build());
		ReturnOrderMapper returns = mapper(ReturnOrderMapper.class, (proxy, method, args) -> {
			if ("insert".equals(method.getName())) {
				applications.add((ReturnOrder) args[0]);
				return 1;
			}
			if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
			assertEquals("selectCount", method.getName());
			var query = (LambdaQueryWrapper<?>) args[0];
			assertTrue(query.getSqlSegment().contains("order_item_id ="));
			assertTrue(query.getSqlSegment().contains("status <>"));
			assertEquals(Set.of(32L, ReturnOrderStatusConstant.CANCELED), Set.copyOf(query.getParamNameValuePairs().values()));
			return applications.stream().filter(application -> application.getStatus() != ReturnOrderStatusConstant.CANCELED).count();
		});
		var service = new ReturnOrderServiceImpl(null, items, orders, payments, null) {
			@Override
			public Class<ReturnOrder> getEntityClass() {
				return ReturnOrder.class;
			}

			@Override
			public ReturnOrderMapper getBaseMapper() {
				return returns;
			}
		};
		var request = new ReturnApplyDTO();
		request.setOrderItemId(32L);
		request.setReason("测试申请");
		TransactionSynchronizationManager.initSynchronization();
		try {
			request.setExpectedRefundAmount(new BigDecimal("85.01"));
			assertTrue(assertThrows(BusinessException.class, () -> service.apply(14L, request, 7L))
					.getMessage().contains("可退上限"));
			request.setExpectedRefundAmount(new BigDecimal("85.00"));
			service.apply(14L, request, 7L);
			assertEquals(ReturnOrderStatusConstant.CANCELED, applications.getFirst().getStatus());
			assertEquals(ReturnOrderStatusConstant.APPLYING, applications.getLast().getStatus());
			assertTrue(assertThrows(BusinessException.class, () -> service.apply(14L, request, 7L))
					.getMessage().contains("已申请过"));
			assertEquals(2, applications.size());
			assertEquals(1, TransactionSynchronizationManager.getSynchronizations().size());
		} finally {
			TransactionSynchronizationManager.clearSynchronization();
		}
	}

	private static void initializeMapping(Class<?> entity) {
		var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), entity.getSimpleName());
		TableInfoHelper.initTableInfo(assistant, entity);
	}

	private static <T> T mapper(Class<T> type, InvocationHandler handler) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
	}
}
