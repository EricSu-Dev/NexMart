package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.model.entity.ai.AiMessage;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AiCurrentOrderContextTest {
	@BeforeAll
	static void initializeOrderMapping() {
		MybatisConfiguration configuration = new MybatisConfiguration();
		MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "order-context-test");
		assistant.setCurrentNamespace(OrderMapper.class.getName());
		TableInfoHelper.initTableInfo(assistant, Order.class);
		MapperBuilderAssistant items = new MapperBuilderAssistant(configuration, "order-item-context-test");
		items.setCurrentNamespace(OrderItemMapper.class.getName());
		TableInfoHelper.initTableInfo(items, OrderItem.class);
	}

	@Test
	void orderCountUsesAllOwnedOrdersAndIncludesBothUnreceivedStatuses() {
		OrderMapper mapper = (OrderMapper) Proxy.newProxyInstance(OrderMapper.class.getClassLoader(),
				new Class<?>[]{OrderMapper.class}, (proxy, method, arguments) -> {
					assertEquals("selectCount", method.getName());
					var query = (LambdaQueryWrapper<?>) arguments[0];
					assertTrue(query.getSqlSegment().contains("user_id ="));
					assertTrue(query.getSqlSegment().contains("status IN"));
					assertEquals(Set.of(7L, 2, 3), Set.copyOf(query.getParamNameValuePairs().values()));
					return 15L;
				});
		var context = new AiContextService(null, null, null, mapper, null, null, null, null, null);
		String result = context.queryOrders(7L, List.of(2, 3), "count");
		assertTrue(result.contains("15 笔"));
		assertTrue(result.contains("待发货和待收货"));
	}

	@Test
	void orderListAndCountBothUseCurrentUserAndIdenticalStatuses() {
		OrderMapper mapper = (OrderMapper) Proxy.newProxyInstance(OrderMapper.class.getClassLoader(),
				new Class<?>[]{OrderMapper.class}, (proxy, method, arguments) -> {
					var query = (LambdaQueryWrapper<?>) arguments[0];
					assertTrue(query.getSqlSegment().contains("user_id ="));
					assertTrue(query.getSqlSegment().contains("status IN"));
					assertEquals(Set.of(8L, 2, 3), Set.copyOf(query.getParamNameValuePairs().values()));
					if (method.getName().equals("selectCount")) return 1L;
					assertEquals("selectList", method.getName());
					Order order = new Order(); order.setOrderNo("ONLY_USER_8"); order.setStatus(3);
					return List.of(order);
				});
		var context = new AiContextService(null, null, null, mapper, null, null, null, null, null);
		String result = context.queryOrders(8L, List.of(2, 3), "list");
		assertTrue(result.contains("ONLY_USER_8"));
		assertTrue(result.contains("共 1 笔"));
	}

	@Test
	void fixedAccountsProduceSeparateCountsAndOwnedList() {
		List<Order> rows = new java.util.ArrayList<>();
		for (int i = 0; i < 3; i++) rows.add(order(7L, 2, "A-D" + i));
		for (int i = 0; i < 5; i++) rows.add(order(7L, 3, "A-R" + i));
		rows.add(order(7L, 4, "A-C"));
		for (int i = 0; i < 2; i++) rows.add(order(8L, 3, "B-R" + i));
		OrderMapper mapper = (OrderMapper) Proxy.newProxyInstance(OrderMapper.class.getClassLoader(),
				new Class<?>[]{OrderMapper.class}, (proxy, method, args) -> {
					LambdaQueryWrapper<?> query = (LambdaQueryWrapper<?>) args[0];
					query.getSqlSegment();
					var params = query.getParamNameValuePairs().values();
					assertTrue(params.contains(7L));
					var found = rows.stream().filter(o -> o.getUserId().equals(7L) && params.contains(o.getStatus())).toList();
					return method.getName().equals("selectCount") ? (long) found.size() : found;
				});
		var context = new AiContextService(null, null, null, mapper, null, null, null, null, null);
		assertTrue(context.queryOrders(7L, List.of(2, 3), "count").contains("8 笔"));
		assertTrue(context.queryOrders(7L, List.of(3), "count").contains("5 笔"));
		assertTrue(context.queryOrders(7L, List.of(2), "count").contains("3 笔"));
		assertTrue(context.queryOrders(7L, List.of(4), "count").contains("1 笔"));
		String list = context.queryOrders(7L, List.of(2, 3), "list");
		assertTrue(list.contains("8 笔"));
		assertTrue(list.contains("A-R4"));
		assertFalse(list.contains("A-C"));
		assertFalse(list.contains("B-R"));
	}

	@Test
	void separateOrderStatsCountsEachStateAcrossTheFullOwnedSet() {
		var states = new java.util.ArrayList<Integer>();
		OrderMapper mapper = (OrderMapper) Proxy.newProxyInstance(OrderMapper.class.getClassLoader(),
				new Class<?>[]{OrderMapper.class}, (proxy, method, arguments) -> {
					assertEquals("selectCount", method.getName());
					var query = (LambdaQueryWrapper<?>) arguments[0];
					String sql = query.getSqlSegment();
					assertTrue(sql.contains("user_id ="));
					assertFalse(sql.toLowerCase().contains("limit"));
					var params = query.getParamNameValuePairs().values();
					assertTrue(params.contains(7L));
					int status = params.stream().filter(Integer.class::isInstance).map(Integer.class::cast).findFirst().orElseThrow();
					states.add(status);
					return status == 2 ? 12L : 18L;
				});
		var context = new AiContextService(null, null, null, mapper, null, null, null, null, null);
		assertEquals("待发货：12 笔\n待收货：18 笔\n以上状态合计 30 笔。", context.queryOrderCounts(7L, List.of(2, 3)));
		assertEquals(List.of(2, 3), states);
	}

	private static Order order(Long user, int status, String number) {
		Order order = new Order(); order.setUserId(user); order.setStatus(status); order.setOrderNo(number); return order;
	}

	@Test
	void addressReplyReadsOnlyTheOwnedOrderAndDoesNotNeedModelOrHistory() {
		Order order = new Order();
		order.setAddress("示例路 1 号");
		AiContextService context = contextWithQuery(query -> {
			assertOwnedOrderQuery(query);
			assertEquals("id,address", query.getSqlSelect());
			return order;
		});

		List<String> reply = chatWithContext(context).chat(7L, 31L, "这单送到哪儿？", null, 21L, null)
				.collectList().block(Duration.ofSeconds(5));

		assertEquals(List.of("这笔订单的收货地址是：示例路 1 号。如需修改，请联系人工客服核实。", "[DONE]"), reply);
	}

	@Test
	void explicitlyNamedOrderTakesPriorityOverAttachedOrderOrRefund() {
		Order order = new Order();
		order.setAddress("示例路 2 号");
		AiContextService context = contextWithQuery(query -> {
			String conditions = query.getSqlSegment();
			assertTrue(conditions.contains("user_id ="));
			assertTrue(conditions.contains(" AND order_no ="));
			assertEquals(Set.of(7L, "NX202606001"), Set.copyOf(query.getParamNameValuePairs().values()));
			assertEquals("id,address", query.getSqlSelect());
			return order;
		});
		var chat = chatWithContext(context);
		var expected = List.of("这笔订单的收货地址是：示例路 2 号。如需修改，请联系人工客服核实。", "[DONE]");
		String question = "订单号 NX202606001 的收货地址是什么？";
		assertEquals(expected, chat.chat(7L, 31L, question, null, 21L, null).collectList().block(Duration.ofSeconds(5)));
		assertEquals(expected, chat.chat(7L, 31L, question, null, null, 22L).collectList().block(Duration.ofSeconds(5)));
	}

	@Test
	void explicitOrderIsRememberedForFollowUpAddressQueries() {
		Order chosen = new Order();
		chosen.setId(22L);
		chosen.setAddress("第二个地址");
		AiContextService context = contextWithQuery(query -> {
			query.getSqlSegment();
			assertTrue(query.getParamNameValuePairs().containsValue(7L));
			assertTrue(query.getParamNameValuePairs().containsValue("NX202606001")
					|| query.getParamNameValuePairs().containsValue(22L));
			return chosen;
		});
		List<Long> updates = new java.util.ArrayList<>();
		var persistence = new AiChatPersistenceService(null, null, null) {
			@Override
			public SessionSummary updateContext(Long user, Long session, AiSession.ContextType type, Long id) {
				assertEquals(AiSession.ContextType.ORDER, type);
				updates.add(id);
				return null;
			}
			@Override
			public List<AiMessage> loadRecent(Long user, Long session, int limit) {
				return List.of();
			}
		};
		var chat = new AiChatService(null, null, context, null, null, null, persistence, new AiChatMemoryService(persistence, null, null, false), List.of());
		var first = chat.chat(7L, 31L, "订单号 NX202606001 的收货地址是什么？", null, 21L, null)
				.collectList().block(Duration.ofSeconds(5));
		assertEquals(List.of(22L), updates);
		var next = chat.chat(7L, 31L, "这单的收货地址是什么？", null, updates.getFirst(), null)
				.collectList().block(Duration.ofSeconds(5));
		assertEquals(first, next);
	}

	@Test
	void missingOrderStopsBeforeAnyModelOrHistoryCall() {
		AiContextService context = contextWithQuery(query -> {
			assertOwnedOrderQuery(query);
			return null;
		});
		assertEquals(List.of("找不到这笔订单，请从我的订单重新打开。", "[DONE]"),
				chatWithContext(context).chat(7L, 31L, "这单多少钱？", null, 21L, null).collectList().block(Duration.ofSeconds(5)));
	}

	@Test
	void orderFactsSeparatePaymentFromAmountAndLeaveOutPersonalFields() {
		Order order = new Order();
		order.setStatus(1);
		order.setPayStatus(0);
		order.setFinalAmount(new BigDecimal("89.90"));
		order.setAddress("示例路 1 号");
		order.setReceiverName("测试收货人");
		order.setReceiverPhone("测试电话");
		AiContextService context = contextWithQuery(query -> {
			assertOwnedOrderQuery(query);
			assertTrue(query.getSqlSelect().contains("order_coupon_discount"));
			assertFalse(query.getSqlSelect().contains("address"));
			assertFalse(query.getSqlSelect().contains("receiver"));
			return order;
		});

		String facts = AiContextService.formatCurrentOrder(context.findCurrentOrder(7L, 21L, false));
		assertTrue(facts.contains("订单状态：待付款"));
		assertTrue(facts.contains("支付状态：未支付"));
		assertTrue(facts.contains("下单时应付金额：89.90 元"));
		assertFalse(facts.contains("示例路 1 号"));
		assertFalse(facts.contains("测试收货人"));
		assertFalse(facts.contains("测试电话"));
	}

	@Test
	void orderFactsTellStatusSpecificNextAction() {
		assertNextStep(1, "继续支付", "取消订单");
		assertNextStep(2, "等待商家处理发货", "查看详情");
		assertNextStep(3, "确认收货", "核对订单信息");
		assertNextStep(4, "评价", "申请退货退款", "再次购买");
		assertNextStep(0, "再次购买");
		assertNextStep(null, "「我的订单」", "人工客服");
		String pendingDelivery = AiContextService.formatCurrentOrder(orderWithStatus(2));
		assertFalse(pendingDelivery.contains("查看发货进度"), pendingDelivery);
		String completed = AiContextService.formatCurrentOrder(orderWithStatus(4));
		assertTrue(completed.contains("未评价的商品"), completed);
		assertTrue(completed.contains("订单完成后 7 天内"), completed);
		assertTrue(completed.contains("未申请过该商品售后"), completed);
		assertTrue(completed.contains("有可退金额"), completed);
		String cancelled = AiContextService.formatCurrentOrder(orderWithStatus(0));
		assertTrue(cancelled.contains("可在「我的订单」查看记录"), cancelled);
	}

	private static Order orderWithStatus(Integer status) {
		Order order = new Order();
		order.setStatus(status);
		return order;
	}

	private void assertNextStep(Integer status, String... expected) {
		Order order = new Order();
		order.setStatus(status);
		String facts = AiContextService.formatCurrentOrder(order);
		assertTrue(facts.contains("下一步可做："), facts);
		for (String item : expected) assertTrue(facts.contains(item), facts);
	}

	@Test
	void describesOnlyItemsFromTheVerifiedOrderAndShowsRecordedDiscounts() {
		Order order = new Order();
		order.setId(21L);
		order.setOrderNo("NX202606001");
		order.setPayStatus(1);
		order.setOrderCouponName("满 100 减 10");
		order.setOrderCouponDiscount(new BigDecimal("10"));
		order.setProductCouponTotalDiscount(new BigDecimal("5"));
		OrderItem item = new OrderItem();
		item.setProductName("通勤耳机");
		item.setSpecName("黑色");
		item.setQuantity(2);
		item.setPrice(new BigDecimal("90"));
		item.setCouponName("耳机专用券");
		item.setCouponDiscount(new BigDecimal("5"));
		OrderItemMapper items = (OrderItemMapper) Proxy.newProxyInstance(OrderItemMapper.class.getClassLoader(),
				new Class<?>[]{OrderItemMapper.class}, (proxy, method, arguments) -> {
					assertEquals("selectList", method.getName());
					LambdaQueryWrapper<?> query = (LambdaQueryWrapper<?>) arguments[0];
					assertTrue(query.getSqlSegment().contains("order_id ="));
					assertEquals(Set.of(21L), Set.copyOf(query.getParamNameValuePairs().values()));
					return List.of(item);
				});
		AiContextService context = contextWithQuery(query -> {
			assertOwnedOrderQuery(query);
			return order;
		}, items);

		String facts = context.describeCurrentOrder(context.findCurrentOrder(7L, 21L, false));
		assertTrue(facts.contains("订单号：NX202606001"));
		assertTrue(facts.contains("订单券优惠（满 100 减 10）：10 元"));
		assertTrue(facts.contains("商品券优惠：5 元"));
		assertTrue(facts.contains("通勤耳机 · 黑色，数量 2，下单时原单价 90 元，商品券「耳机专用券」优惠 5 元"));
	}

	@Test
	void recognizesDeliveryAddressWithoutConfusingReturnAddresses() {
		assertTrue(AiContextService.isDeliveryAddressQuestion("查看这单的 收货地址"));
		assertTrue(AiContextService.isDeliveryAddressQuestion("这单寄到什么地方了？"));
		assertFalse(AiContextService.isDeliveryAddressQuestion("退货地址是什么？"));
		assertFalse(AiContextService.isDeliveryAddressQuestion("这单发货了吗？"));
		assertEquals("这笔订单暂无收货地址记录，可以打开订单详情核对。", AiContextService.formatDeliveryAddress(new Order()));
	}

	private void assertOwnedOrderQuery(LambdaQueryWrapper<Order> query) {
		String conditions = query.getSqlSegment();
		assertTrue(conditions.contains("user_id ="));
		assertTrue(conditions.contains(" AND id ="));
		assertEquals(Set.of(7L, 21L), Set.copyOf(query.getParamNameValuePairs().values()));
	}

	private AiContextService contextWithQuery(Function<LambdaQueryWrapper<Order>, Order> select) {
		return contextWithQuery(select, null);
	}

	@SuppressWarnings("unchecked")
	private AiContextService contextWithQuery(Function<LambdaQueryWrapper<Order>, Order> select, OrderItemMapper items) {
		OrderMapper mapper = (OrderMapper) Proxy.newProxyInstance(OrderMapper.class.getClassLoader(),
				new Class<?>[]{OrderMapper.class}, (proxy, method, arguments) -> {
					assertEquals("selectOne", method.getName());
					return select.apply((LambdaQueryWrapper<Order>) arguments[0]);
				});
		return new AiContextService(null, null, null, mapper, items, null, null, null, null);
	}

	private AiChatService chatWithContext(AiContextService context) {
		return new AiChatService(null, null, context, null, null, null, null, new AiChatMemoryService(null, null, null, false), List.of());
	}
}
