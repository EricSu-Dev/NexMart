package com.nex.nexmart.service.impl.seckill;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.nex.nexmart.common.constant.RabbitMQConstants;
import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.config.MybatisPlusConfig;
import com.nex.nexmart.config.RabbitMQConfig;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.mapper.base.AddressMapper;
import com.nex.nexmart.mapper.base.CouponMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.ProductSpecMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.dto.seckill.BindSeckillItemDTO;
import com.nex.nexmart.model.dto.seckill.SeckillProductOrderDTO;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.rabbit.mq.consumer.OrderMQConsumer;
import com.nex.nexmart.rabbit.mq.message.SeckillProductOrderMessage;
import com.nex.nexmart.service.impl.AddressServiceImpl;
import com.nex.nexmart.service.impl.coupon.CouponUserServiceImpl;
import com.nex.nexmart.service.impl.order.OrderItemServiceImpl;
import com.nex.nexmart.service.impl.order.OrderServiceImpl;
import com.nex.nexmart.service.impl.product.ProductServiceImpl;
import com.nex.nexmart.service.impl.product.ProductSpecServiceImpl;
import com.nex.nexmart.service.intf.coupon.CouponService;
import com.nex.nexmart.websocket.CsWebSocketSessionManager;
import com.nex.nexmart.websocket.WebSocketSessionManager;
import com.rabbitmq.client.Channel;
import org.apache.ibatis.mapping.Environment;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class SeckillUnbindStockTest {
	private static final long ACTIVITY = 30L;
	private static final long ITEM = 7L;
	private static final long USER = 9L;
	private JdbcTemplate sql;
	private TransactionTemplate transaction;
	private SeckillItemServiceImpl items;
	private SeckillActivityServiceImpl activities;
	private SeckillOrderServiceImpl checkout;
	private OrderServiceImpl orders;
	private OrderMapper orderMapper;
	private SeckillItemMapper itemMapper;
	private RedisTemplate<String, String> redis;
	private RabbitMQConfig rabbit;
	private final List<String> notifications = new ArrayList<>();
	private final Map<String, Map<Object, Object>> claims = new ConcurrentHashMap<>();
	private final AtomicReference<SeckillProductOrderMessage> message = new AtomicReference<>();

	@BeforeEach
	@SuppressWarnings("unchecked")
	void setUp() {
		var source = new JdbcDataSource();
		source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=6000");
		sql = new JdbcTemplate(source);
		transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
		sql.execute("""
				CREATE TABLE seckill_activity(id BIGINT PRIMARY KEY, name VARCHAR(100), activity_type INT,
				  description VARCHAR(255), start_time TIMESTAMP, end_time TIMESTAMP, status INT, created_at TIMESTAMP, updated_at TIMESTAMP);
				CREATE TABLE seckill_item(id BIGINT PRIMARY KEY, activity_id BIGINT, item_type INT, product_id BIGINT,
				  product_spec_id BIGINT, seckill_price DECIMAL(10,2), coupon_id BIGINT, seckill_stock INT,
				  sold_count INT, per_limit INT, status INT, created_at TIMESTAMP, updated_at TIMESTAMP);
				CREATE TABLE product(id BIGINT PRIMARY KEY, name VARCHAR(100), category_id BIGINT, description VARCHAR(255),
				  price DECIMAL(10,2), stock INT, status INT, cover_url VARCHAR(255), created_at TIMESTAMP, updated_at TIMESTAMP,
				  has_spec INT, sales INT);
				CREATE TABLE product_spec(id BIGINT PRIMARY KEY, product_id BIGINT, spec_name VARCHAR(100),
				  sort INT, created_at TIMESTAMP, stock INT);
				CREATE TABLE address(id BIGINT PRIMARY KEY, user_id BIGINT, receiver_name VARCHAR(50), receiver_phone VARCHAR(50),
				  province VARCHAR(50), city VARCHAR(50), district VARCHAR(50), detail_address VARCHAR(50),
				  is_default INT, created_at TIMESTAMP, updated_at TIMESTAMP);
				CREATE TABLE `order`(id BIGINT AUTO_INCREMENT PRIMARY KEY, order_no VARCHAR(64) UNIQUE, user_id BIGINT,
				  address_id BIGINT, status INT, pay_status INT, original_amount DECIMAL(10,2), final_amount DECIMAL(10,2),
				  order_coupon_name VARCHAR(100), promotion_total_discount DECIMAL(10,2), product_coupon_total_discount DECIMAL(10,2),
				  order_coupon_discount DECIMAL(10,2), receiver_name VARCHAR(50), receiver_phone VARCHAR(50), address VARCHAR(100),
				  remark VARCHAR(100), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP, complete_time TIMESTAMP,
				  seckill_item_id BIGINT, seckill_discount DECIMAL(10,2));
				CREATE TABLE order_item(id BIGINT AUTO_INCREMENT PRIMARY KEY, order_id BIGINT, product_id BIGINT,
				  product_name VARCHAR(50), cover_url VARCHAR(255), quantity INT, spec_name VARCHAR(50), price DECIMAL(10,2),
				  promotional_price DECIMAL(10,2), coupon_discount DECIMAL(10,2), seckill_price DECIMAL(10,2),
				  promotion_name VARCHAR(50), coupon_name VARCHAR(50), seckill_name VARCHAR(50));
				CREATE TABLE coupon_user(id BIGINT PRIMARY KEY, order_id BIGINT, status INT, used_at TIMESTAMP, order_item_id BIGINT);
				CREATE TABLE coupon(id BIGINT PRIMARY KEY, name VARCHAR(100), discount_type INT, discount_amount DECIMAL(10,2),
				  discount_rate DECIMAL(4,2), remained INT, total INT, per_limit INT, receive_start TIMESTAMP, receive_end TIMESTAMP,
				  receive_channel INT);
				""");
		new ResourceDatabasePopulator(new ClassPathResource("sql/migrations/20261220_seckill_reservation.sql")).execute(source);
		sql.update("INSERT INTO product(id,name,price,stock,status,has_spec,sales) VALUES (10,'fixture',99,100,1,1,0)");
		sql.update("INSERT INTO product_spec(id,product_id,spec_name,stock) VALUES (101,10,'A',70),(102,10,'B',30)");
		sql.update("INSERT INTO address(id,user_id,receiver_name) VALUES (4,9,'fixture')");
		addActivity(ACTIVITY);
		addActivity(31);
		sql.update("INSERT INTO seckill_item(id,item_type,product_id,product_spec_id,seckill_price,seckill_stock,sold_count,per_limit,status) "
				+ "VALUES (7,1,10,101,30,20,0,1,1)");

		var configuration = new MybatisConfiguration(new Environment("test", new SpringManagedTransactionFactory(), source));
		configuration.setMapUnderscoreToCamelCase(true);
		configuration.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor());
		for (Class<?> mapper : List.of(SeckillActivityMapper.class, SeckillItemMapper.class, OrderMapper.class,
				OrderItemMapper.class, ProductMapper.class, ProductSpecMapper.class, AddressMapper.class, CouponUserMapper.class,
				CouponMapper.class)) {
			configuration.addMapper(mapper);
		}
		var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
		var activityMapper = session.getMapper(SeckillActivityMapper.class);
		itemMapper = session.getMapper(SeckillItemMapper.class);
		orderMapper = session.getMapper(OrderMapper.class);
		var product = mapped(new ProductServiceImpl(null, null, null, null, null, null), session.getMapper(ProductMapper.class));
		var spec = mapped(new ProductSpecServiceImpl(), session.getMapper(ProductSpecMapper.class));
		var addresses = mapped(new AddressServiceImpl(), session.getMapper(AddressMapper.class));
		var orderItems = mapped(new OrderItemServiceImpl(), session.getMapper(OrderItemMapper.class));
		var couponUsers = session.getMapper(CouponUserMapper.class);
		var couponMapper = session.getMapper(CouponMapper.class);
		var userCoupons = mapped(new CouponUserServiceImpl(couponUsers, null, null, null, null), couponUsers);
		redis = new RedisTemplate<>() {
			@Override
			public <K, V> HashOperations<String, K, V> opsForHash() {
				return (HashOperations<String, K, V>) Proxy.newProxyInstance(HashOperations.class.getClassLoader(),
						new Class<?>[]{HashOperations.class}, (proxy, method, args) -> {
							String key = (String) args[0];
							return switch (method.getName()) {
								case "size" -> (long) claimMap(key).size();
								case "get" -> claimMap(key).get(args[1]);
								case "values" -> new ArrayList<>(claimMap(key).values());
								case "put" -> {
									claims.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>()).put(args[1], args[2]);
									yield null;
								}
								case "delete" -> java.util.Arrays.stream((Object[]) args[1])
										.filter(field -> claimMap(key).remove(field) != null).count();
								default -> throw new AssertionError(method);
							};
						});
			}

			@Override
			public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
				assertTrue(script.getScriptAsString().contains("EXPIREAT"));
				claims.computeIfAbsent(keys.getFirst(), ignored -> new ConcurrentHashMap<>()).put(args[0], args[1]);
				return script.getResultType().cast(1L);
			}
			@Override public Boolean delete(String key) { return true; }
			@Override public Long delete(java.util.Collection<String> keys) { return (long) keys.size(); }
		};
		rabbit = new RabbitMQConfig() {
			@Override
			public void sendSeckillMessage(String exchange, String routingKey, Object payload, Runnable onExhausted,
			                               BooleanSupplier deliveredCheck) {
				assertEquals(RabbitMQConstants.SECKILL_ORDER_EXCHANGE, exchange);
				assertEquals(RabbitMQConstants.SECKILL_PRODUCT_ORDER_ROUTING_KEY, routingKey);
				message.set((SeckillProductOrderMessage) payload);
			}
			@Override public void sendOrderTimeoutMessage(Long orderId) {}
		};
		var admin = new WebSocketSessionManager() {
			@Override public void broadcast(String message) { notifications.add(message); }
		};

		var coupons = (CouponService) Proxy.newProxyInstance(CouponService.class.getClassLoader(), new Class<?>[]{CouponService.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "getById" -> sql.queryForObject("SELECT id,name,receive_end FROM coupon WHERE id=?", (row, index) -> {
						var coupon = new Coupon();
						coupon.setId(row.getLong("id"));
						coupon.setName(row.getString("name"));
						coupon.setReceiveEnd(row.getObject("receive_end", LocalDateTime.class));
						return coupon;
					}, args[0]);
					case "lambdaUpdate" -> new LambdaUpdateChainWrapper<Coupon>(couponMapper);
					default -> throw new AssertionError(method);
				});
		items = mapped(new SeckillItemServiceImpl(coupons, product, activityMapper, orderMapper, null, spec, transaction, redis), itemMapper);
		activities = mapped(new SeckillActivityServiceImpl(items, redis, itemMapper, orderMapper), activityMapper);
		orders = mapped(new OrderServiceImpl(orderItems, null, product, null, spec, null, null,
				admin, null, userCoupons, null, null, items, null, rabbit, redis), orderMapper);
		checkout = new SeckillOrderServiceImpl(items, activities, product, spec, orders, orderItems, addresses,
				null, rabbit, null, redis, activityMapper, orderMapper, new CsWebSocketSessionManager());
	}

	@AfterEach
	void close() {
		if (sql != null) sql.execute("SHUTDOWN");
	}

	@Test
	void boundItemRestoresOnlyItsOwnSpecAndProductBeforeUnbinding() {
		bind(ACTIVITY);
		assertStock(80, 50, 20);
		inTransaction(() -> items.deleteBind(request(ACTIVITY)));
		assertStock(100, 70, 20);
		assertNull(itemMapper.selectById(ITEM).getActivityId());
		assertNull(itemMapper.selectById(ITEM).getReservationId());
	}

	@Test
	void missingSpecLeavesProductUntouchedAndKeepsBinding() {
		bind(ACTIVITY);
		sql.update("DELETE FROM product_spec WHERE id=101");
		assertThrows(BusinessException.class, () -> inTransaction(() -> items.deleteBind(request(ACTIVITY))));
		assertEquals(80, productStock());
		assertEquals(ACTIVITY, itemMapper.selectById(ITEM).getActivityId());
		assertEquals(20, seckillStock());
	}

	@Test
	void expiredTaskRecordsSettlementAndLaterUnbindDoesNotReturnAgain() {
		bind(ACTIVITY);
		expire();
		items.returnExpiredActivityStock();
		assertStock(100, 70, 0);
		assertTrue(itemMapper.selectById(ITEM).getStockSettled());
		items.returnExpiredActivityStock();
		inTransaction(() -> items.deleteBind(request(ACTIVITY)));
		assertStock(100, 70, 0);
	}

	@Test
	void reservedItemQueryDistinguishesZeroBalanceSettlementAndPendingOrder() {
		bind(ACTIVITY);
		long order = buy();
		sql.update("UPDATE seckill_item SET seckill_stock=0 WHERE id=7");
		expire();
		items.returnExpiredActivityStock();
		assertEquals(ITEM, itemMapper.selectReservedProductItem(10L, List.of(101L)));
		assertNull(itemMapper.selectReservedProductItem(10L, List.of(102L)));
		inTransaction(() -> orders.cancelOrder(order, USER));
		assertNull(itemMapper.selectReservedProductItem(10L, List.of(101L)));
	}

	@Test
	void expiryThenManualCancelReturnsOnlyTheOriginalSpecAndMainTotal() {
		bind(ACTIVITY);
		long order = buy();
		assertStock(80, 50, 19);
		expire();
		items.returnExpiredActivityStock();
		assertStock(99, 69, 0);
		inTransaction(() -> orders.cancelOrder(order, USER));
		inTransaction(() -> orders.cancelOrderByTimeout(order));
		items.returnExpiredActivityStock();
		assertStock(100, 70, 0);
		assertEquals(0, orderMapper.selectById(order).getStatus());
	}

	@Test
	void timeoutBeforeSettlementReturnsActualQuantityAndDoesNotReopenEndedStock() throws Exception {
		bind(ACTIVITY);
		long order = buy();
		expire(); // An expired but unswept binding still owns its balance.
		List<Long> acknowledged = new ArrayList<>();
		var channel = (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class<?>[]{Channel.class},
				(proxy, method, args) -> {
					assertEquals("basicAck", method.getName());
					acknowledged.add((Long) args[0]);
					return null;
				});
		var proxy = new ProxyFactory(orders);
		proxy.setProxyTargetClass(true);
		proxy.addAdvice(new TransactionInterceptor(transaction.getTransactionManager(), new AnnotationTransactionAttributeSource()));
		var consumer = new OrderMQConsumer((OrderServiceImpl) proxy.getProxy(), redis, new CsWebSocketSessionManager(),
				checkout, null);
		consumer.handleOrderTimeout(Map.of("orderId", order), channel, 1L, null);
		consumer.handleOrderTimeout(Map.of("orderId", order), channel, 2L, 1);
		assertEquals(List.of(1L, 2L), acknowledged);
		assertStock(80, 50, 20);
		assertThrows(BusinessException.class, this::submit);
		items.returnExpiredActivityStock();
		assertStock(100, 70, 0);
	}

	@Test
	void expiryAndTimeoutSerializeEvenWhenExpiryObservedZeroRemaining() throws Exception {
		sql.update("UPDATE seckill_item SET seckill_stock=1 WHERE id=7");
		bind(ACTIVITY);
		long order = buy();
		assertStock(99, 69, 0);
		expire();

		var settledUncommitted = new CountDownLatch(1);
		var releaseSettlement = new CountDownLatch(1);
		var cancelling = new CountDownLatch(1);
		try (var executor = Executors.newFixedThreadPool(2)) {
			var expiry = executor.submit(() -> inTransaction(() -> {
				items.settleExpiredActivity(ACTIVITY, LocalDateTime.now());
				settledUncommitted.countDown();
				await(releaseSettlement);
			}));
			try {
				await(settledUncommitted);
				var cancel = executor.submit(() -> inTransaction(() -> {
					cancelling.countDown();
					orders.cancelOrderByTimeout(order);
				}));
				await(cancelling);
				assertThrows(TimeoutException.class, () -> cancel.get(250, TimeUnit.MILLISECONDS));
				releaseSettlement.countDown();
				cancel.get(5, TimeUnit.SECONDS);
			} finally {
				releaseSettlement.countDown();
			}
			expiry.get(5, TimeUnit.SECONDS);
		}
		assertStock(100, 70, 0);
	}

	@Test
	void manualAndTimeoutCancellationRaceOneRestorationAndPaidOrderIsSkipped() throws Exception {
		bind(ACTIVITY);
		long order = buy();
		var cancelledUncommitted = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		try (var executor = Executors.newFixedThreadPool(2)) {
			var manual = executor.submit(() -> inTransaction(() -> {
				orders.cancelOrder(order, USER);
				cancelledUncommitted.countDown();
				await(release);
			}));
			try {
				await(cancelledUncommitted);
				var timeout = executor.submit(() -> inTransaction(() -> orders.cancelOrderByTimeout(order)));
				assertThrows(TimeoutException.class, () -> timeout.get(250, TimeUnit.MILLISECONDS));
				release.countDown();
				timeout.get(5, TimeUnit.SECONDS);
			} finally {
				release.countDown();
			}
			manual.get(5, TimeUnit.SECONDS);
		}
		assertStock(80, 50, 20);
		long paid = buy();
		sql.update("UPDATE `order` SET pay_status=1,status=2 WHERE id=?", paid);
		inTransaction(() -> orders.cancelOrderByTimeout(paid));
		assertThrows(BusinessException.class, () -> inTransaction(() -> orders.cancelOrder(paid, USER)));
		assertStock(80, 50, 19);
	}

	@Test
	void failedSpecUpdateRollsBackCancellationAndDoesNotNotifyAdmin() {
		bind(ACTIVITY);
		long order = buy();
		expire();
		items.returnExpiredActivityStock();
		sql.update("DELETE FROM product_spec WHERE id=101");
		assertThrows(BusinessException.class, () -> inTransaction(() -> orders.cancelOrder(order, USER)));
		assertEquals(1, orderMapper.selectById(order).getStatus());
		assertEquals(99, productStock());
		assertEquals(0, seckillStock());
		assertTrue(notifications.isEmpty());
	}

	@Test
	void unfinishedOrdersAndInflightClaimsProtectZeroBalanceCleanupAndReceiptStillWorks() {
		sql.update("UPDATE seckill_item SET seckill_stock=1 WHERE id=7");
		bind(ACTIVITY);
		var accepted = submit();
		assertThrows(BusinessException.class, () -> inTransaction(() -> items.deleteBind(request(ACTIVITY))));
		assertThrows(BusinessException.class, () -> inTransaction(() -> activities.deleteActivity(ACTIVITY)));
		long order = consume(accepted);
		assertEquals(0, seckillStock());
		expire();
		items.returnExpiredActivityStock();
		for (int status : List.of(1, 2, 3)) {
			sql.update("UPDATE `order` SET status=? WHERE id=?", status, order);
			assertThrows(BusinessException.class, () -> inTransaction(() -> items.deleteBind(request(ACTIVITY))));
			assertThrows(BusinessException.class, () -> inTransaction(() -> activities.deleteActivity(ACTIVITY)));
			assertThrows(BusinessException.class, () -> inTransaction(() -> items.removeItem(ITEM)));
		}
		inTransaction(() -> orders.confirmReceipt(order, USER));
		assertEquals(1, itemMapper.selectById(ITEM).getSoldCount());
		inTransaction(() -> items.deleteBind(request(ACTIVITY)));
		inTransaction(() -> activities.deleteActivity(ACTIVITY));
		inTransaction(() -> items.updateStatus(ITEM, 2));
		inTransaction(() -> items.removeItem(ITEM));
		assertNotNull(orderMapper.selectById(order));
		assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM order_item WHERE order_id=?", Integer.class, order));
	}

	@Test
	void rebindUsesDifferentReservationAndLateMessageOrCallbackCannotAffectIt() {
		bind(ACTIVITY);
		var old = submit();
		checkout.releaseProductClaim(old); // Exhausted publisher/consumer callback.
		inTransaction(() -> items.deleteBind(request(ACTIVITY)));
		bind(31);
		var current = submit();
		assertNotEquals(old.getReservationId(), current.getReservationId());
		assertThrows(BusinessException.class, () -> consume(old));
		checkout.releaseProductClaim(old);
		long order = consume(current);
		assertEquals(order, consume(current));
		assertEquals(31L, orderMapper.selectById(order).getSeckillActivityId());
		assertStock(80, 50, 19);
		assertThrows(BusinessException.class, this::submit);
		inTransaction(() -> orders.cancelOrder(order, USER));
		assertStock(80, 50, 20);
		submit(); // The cancelled order no longer consumes a purchase limit.
	}

	@Test
	void disabledBindingHoldsUntilExpiryAndCannotBeReopenedAfterSettlement() {
		bind(ACTIVITY);
		long order = buy();
		inTransaction(() -> activities.updateStatus(ACTIVITY, 2));
		assertThrows(BusinessException.class, this::submit);
		inTransaction(() -> orders.cancelOrder(order, USER));
		assertStock(80, 50, 20);
		inTransaction(() -> activities.updateStatus(ACTIVITY, 1));
		long second = buy();
		inTransaction(() -> activities.updateStatus(ACTIVITY, 2));
		expire();
		items.returnExpiredActivityStock();
		assertStock(99, 69, 0);
		assertThrows(BusinessException.class, () -> inTransaction(() -> activities.updateStatus(ACTIVITY, 1)));
		inTransaction(() -> orders.cancelOrderByTimeout(second));
		assertStock(100, 70, 0);
	}

	@Test
	void legacyUnknownDoesNotInventSettlementOrChangeInventory() {
		sql.update("UPDATE seckill_item SET activity_id=30 WHERE id=7");
		expire();
		items.returnExpiredActivityStock();
		assertStock(100, 70, 20);
		assertNull(itemMapper.selectById(ITEM).getStockSettled());
		assertEquals(1, sql.queryForObject("SELECT status FROM seckill_activity WHERE id=30", Integer.class));
		assertThrows(BusinessException.class, () -> inTransaction(() -> items.deleteBind(request(ACTIVITY))));
		assertThrows(BusinessException.class, () -> inTransaction(() -> activities.deleteActivity(ACTIVITY)));
		sql.update("INSERT INTO `order`(id,order_no,user_id,status,pay_status,final_amount,seckill_item_id) "
				+ "VALUES(123,'legacy',9,1,0,30,7)");
		sql.update("INSERT INTO order_item(order_id,product_id,quantity,spec_name) VALUES(123,10,1,'A')");
		assertThrows(BusinessException.class, () -> inTransaction(() -> orders.cancelOrder(123L, USER)));
		assertStock(100, 70, 20);
		assertEquals(1, orderMapper.selectById(123L).getStatus());
	}

	@Test
	void ordinaryCancellationStillRestoresOrdinaryStockWithoutAReservation() {
		sql.update("UPDATE product SET stock=97 WHERE id=10");
		sql.update("UPDATE product_spec SET stock=67 WHERE id=101");
		sql.update("INSERT INTO `order`(id,order_no,user_id,status,pay_status,final_amount) VALUES(123,'regular',9,1,0,30)");
		sql.update("INSERT INTO order_item(order_id,product_id,quantity,spec_name) VALUES(123,10,3,'A')");
		inTransaction(() -> orders.cancelOrderByTimeout(123L));
		assertStock(100, 70, 20);
		assertEquals(0, orderMapper.selectById(123L).getStatus());
	}

	@Test
	void oldOrderCannotWriteIntoAnotherBindingEvenWithTheSameItemId() {
		bind(ACTIVITY);
		String oldReservation = itemMapper.selectById(ITEM).getReservationId();
		inTransaction(() -> items.deleteBind(request(ACTIVITY)));
		bind(31);
		sql.update("INSERT INTO `order`(id,order_no,user_id,status,pay_status,final_amount,seckill_item_id,"
				+ "seckill_activity_id,seckill_reservation_id) VALUES(123,'stale',9,1,0,30,7,30,?)", oldReservation);
		sql.update("INSERT INTO order_item(order_id,product_id,quantity,spec_name) VALUES(123,10,1,'A')");
		assertThrows(BusinessException.class, () -> inTransaction(() -> orders.cancelOrderByTimeout(123L)));
		assertEquals(1, orderMapper.selectById(123L).getStatus());
		assertStock(80, 50, 20);
	}

	@Test
	void couponExpiryStillClearsOnlyCouponCountersWithoutReturningProductStock() {
		sql.update("UPDATE seckill_activity SET activity_type=2,end_time=? WHERE id=30", LocalDateTime.now().minusHours(1));
		sql.update("UPDATE seckill_item SET item_type=2,activity_id=30,coupon_id=36 WHERE id=7");
		inTransaction(items::returnExpiredCouponActivityStock);
		assertEquals(2, sql.queryForObject("SELECT status FROM seckill_activity WHERE id=30", Integer.class));
		assertStock(100, 70, 20);
		assertNull(itemMapper.selectById(ITEM).getReservationId());
		assertTrue(claims.keySet().stream().noneMatch(key -> key.startsWith(RedisSeckillConstants.SECKILL_PRODUCT_PENDING)));
	}

	@Test
	void productBindingCandidatesFilterZeroStockBeforePagination() {
		sql.update("INSERT INTO seckill_item(id,item_type,product_id,seckill_stock,activity_id,created_at) VALUES (8,1,10,0,NULL,CURRENT_TIMESTAMP),(9,1,10,0,30,CURRENT_TIMESTAMP)");
		var candidates = items.productList(1, 1, false, null, true);
		assertEquals(1, candidates.getTotal());
		assertEquals(ITEM, candidates.getRecords().getFirst().getId());
		assertEquals(2, items.productList(1, 10, true, null, false).getTotal());
		assertEquals(9L, items.productList(1, 10, false, ACTIVITY, false).getRecords().getFirst().getId());
	}

	@Test
	void couponBindingCandidatesExcludeExpiredCouponsButManagementCanStillFindThem() {
		LocalDateTime now = LocalDateTime.now();
		sql.update("INSERT INTO coupon(id,name,receive_start,receive_end) VALUES (1,'valid',?,?),(2,'expired',?,?)",
				now.plusMinutes(5), now.plusHours(1), now.minusHours(2), now.minusMinutes(5));
		sql.update("INSERT INTO seckill_item(id,item_type,coupon_id,activity_id,status,created_at) VALUES "
				+ "(8,2,1,NULL,1,CURRENT_TIMESTAMP),(9,2,2,NULL,1,CURRENT_TIMESTAMP),(11,2,2,30,1,CURRENT_TIMESTAMP)");
		var candidates = items.couponList(1, 1, false, null, true);
		assertEquals(1, candidates.getTotal());
		assertEquals(8L, candidates.getRecords().getFirst().getId());
		assertEquals(2, items.couponList(1, 10, true, null, false).getTotal());
		assertEquals(11L, items.couponList(1, 10, false, ACTIVITY, false).getRecords().getFirst().getId());

		sql.update("UPDATE seckill_activity SET activity_type=2 WHERE id=30");
		var request = request(ACTIVITY);
		request.setItemIds(List.of(9L));
		assertTrue(assertThrows(BusinessException.class, () -> inTransaction(() -> items.bindActivity(request)))
				.getMessage().contains("已过领取截止时间"));
		assertNull(itemMapper.selectById(9L).getActivityId());
	}

	@Test
	void deletedCouponItemsAreHiddenFromManagementAndUnboundLists() {
		LocalDateTime now = LocalDateTime.now();
		sql.update("INSERT INTO coupon(id,name,receive_start,receive_end) VALUES (1,'valid',?,?),(2,'will-delete',?,?)",
				now.minusHours(1), now.plusHours(1), now.minusHours(1), now.plusHours(1));
		sql.update("INSERT INTO seckill_item(id,item_type,coupon_id,activity_id,status,created_at) VALUES "
				+ "(8,2,1,NULL,1,CURRENT_TIMESTAMP),(9,2,2,NULL,1,CURRENT_TIMESTAMP),(12,2,999,NULL,1,CURRENT_TIMESTAMP)");
		assertEquals(2, items.couponList(1, 20, false, null, false).getTotal());
		assertEquals(2, items.couponList(1, 20, true, null, false).getTotal());
		sql.update("DELETE FROM coupon WHERE id=2");
		var after = items.couponList(1, 20, false, null, false);
		assertEquals(1, after.getTotal());
		assertEquals(8L, after.getRecords().getFirst().getId());
		assertEquals(1, items.couponList(1, 20, true, null, false).getTotal());
	}

	@Test
	void deletedProductItemsAreHiddenFromManagementList() {
		sql.update("INSERT INTO seckill_item(id,item_type,product_id,seckill_price,seckill_stock,sold_count,per_limit,status,created_at) "
				+ "VALUES (12,1,10,30,5,0,1,1,CURRENT_TIMESTAMP),(13,1,999,10,1,0,1,1,CURRENT_TIMESTAMP)");
		var page = items.productList(1, 20, false, null, false);
		assertEquals(2, page.getTotal());
		assertTrue(page.getRecords().stream().map(v -> v.getId()).allMatch(id -> id == 7L || id == 12L));
	}

	@Test
	void danglingActivityIdIsTreatedAsUnboundForFilterEditRebindAndDelete() {
		LocalDateTime now = LocalDateTime.now();
		sql.update("INSERT INTO coupon(id,name,receive_start,receive_end) VALUES (1,'valid',?,?)", now.minusHours(1), now.plusHours(1));
		sql.update("INSERT INTO seckill_item(id,item_type,product_id,product_spec_id,seckill_price,seckill_stock,sold_count,per_limit,status,activity_id,created_at) "
				+ "VALUES (12,1,10,102,30,5,0,1,1,99,CURRENT_TIMESTAMP)");
		sql.update("INSERT INTO seckill_item(id,item_type,coupon_id,activity_id,status,created_at) VALUES (8,2,1,99,1,CURRENT_TIMESTAMP)");
		// 列表显示未绑定，“只看未绑定”和绑定候选都包含失效绑定的遗留项
		assertEquals(2, items.productList(1, 10, true, null, false).getTotal());
		assertEquals(2, items.productList(1, 10, false, null, true).getTotal());
		assertEquals(1, items.couponList(1, 10, true, null, false).getTotal());
		assertEquals(1, items.couponList(1, 10, false, null, true).getTotal());

		// 失效绑定的商品项可以下架、修改和重新绑定
		inTransaction(() -> items.updateStatus(12L, 2));
		inTransaction(() -> items.updateItem(12L, new java.math.BigDecimal("25.00"), 2));
		assertEquals(0, new java.math.BigDecimal("25.00").compareTo(sql.queryForObject("SELECT seckill_price FROM seckill_item WHERE id=12", java.math.BigDecimal.class)));
		inTransaction(() -> items.updateStatus(12L, 1));
		var rebind = request(ACTIVITY, 12L);
		inTransaction(() -> items.bindActivity(rebind));
		var bound = itemMapper.selectById(12L);
		assertEquals(ACTIVITY, bound.getActivityId());
		assertNotNull(bound.getReservationId());
		assertEquals(Boolean.FALSE, bound.getStockSettled());
		assertEquals(95, productStock());
		assertEquals(25, sql.queryForObject("SELECT stock FROM product_spec WHERE id=102", Integer.class));
		// 真正绑定到现存活动的秒杀项仍然受保护
		var protectedError = assertThrows(BusinessException.class, () -> inTransaction(() -> items.removeItem(12L)));
		assertEquals("请先解除活动绑定后再删除秒杀项", protectedError.getMessage());

		// 失效绑定的券项可直接删除，并归还订单券领取渠道
		sql.update("UPDATE coupon SET receive_channel=3 WHERE id=1");
		inTransaction(() -> items.removeItem(8L));
		assertNull(itemMapper.selectById(8L));
		assertNull(sql.queryForObject("SELECT receive_channel FROM coupon WHERE id=1", Integer.class));
	}

	private void addActivity(long id) {
		LocalDateTime now = LocalDateTime.now();
		sql.update("INSERT INTO seckill_activity(id,name,activity_type,start_time,end_time,status) VALUES (?,'fixture',1,?,?,1)",
				id, now.minusHours(2), now.plusHours(2));
	}

	private void expire() {
		sql.update("UPDATE seckill_activity SET end_time=? WHERE id=30", LocalDateTime.now().minusHours(1));
	}

	private void bind(long activity) {
		inTransaction(() -> items.bindActivity(request(activity)));
	}

	private BindSeckillItemDTO request(long activity) {
		return request(activity, ITEM);
	}

	private BindSeckillItemDTO request(long activity, Long... itemIds) {
		var dto = new BindSeckillItemDTO();
		dto.setActivityId(activity);
		dto.setItemIds(List.of(itemIds));
		return dto;
	}

	private SeckillProductOrderMessage submit() {
		var dto = new SeckillProductOrderDTO();
		dto.setAddressId(4L);
		dto.setSeckillItemId(ITEM);
		inTransaction(() -> checkout.createProductOrder(USER, dto));
		return message.get();
	}

	private long buy() {
		return consume(submit());
	}

	private long consume(SeckillProductOrderMessage request) {
		inTransaction(() -> checkout.createProductOrderAsync(request));
		String number = "SK" + request.getMessageId().replace("-", "");
		return sql.queryForObject("SELECT id FROM `order` WHERE order_no=?", Long.class, number);
	}

	private Integer productStock() {
		return sql.queryForObject("SELECT stock FROM product WHERE id=10", Integer.class);
	}

	private Integer seckillStock() {
		return itemMapper.selectById(ITEM).getSeckillStock();
	}

	private void assertStock(int product, int spec, int seckill) {
		assertEquals(product, productStock());
		assertEquals(spec, sql.queryForObject("SELECT stock FROM product_spec WHERE id=101", Integer.class));
		assertEquals(30, sql.queryForObject("SELECT stock FROM product_spec WHERE id=102", Integer.class));
		assertEquals(seckill, seckillStock());
	}

	private Map<Object, Object> claimMap(String key) {
		return claims.getOrDefault(key, new ConcurrentHashMap<>());
	}

	private void inTransaction(Runnable action) {
		transaction.executeWithoutResult(status -> action.run());
	}

	private static void await(CountDownLatch latch) {
		try {
			assertTrue(latch.await(5, TimeUnit.SECONDS));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private static <T> T mapped(T service, Object mapper) {
		ReflectionTestUtils.setField(service, "baseMapper", mapper);
		return service;
	}
}
