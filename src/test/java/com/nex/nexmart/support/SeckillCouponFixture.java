package com.nex.nexmart.support;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.config.MybatisPlusConfig;
import com.nex.nexmart.config.RabbitMQConfig;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.mapper.base.CouponMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage;
import com.nex.nexmart.service.impl.seckill.SeckillActivityServiceImpl;
import com.nex.nexmart.service.impl.seckill.SeckillItemServiceImpl;
import com.nex.nexmart.service.impl.seckill.SeckillOrderServiceImpl;
import com.nex.nexmart.websocket.CsWebSocketSessionManager;
import org.apache.ibatis.mapping.Environment;
import org.h2.jdbcx.JdbcDataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 秒杀订单券隔离测试夹具：H2（MySQL 兼容模式）+ Redis/RabbitMQ/WebSocket 替身。
 */
public class SeckillCouponFixture implements AutoCloseable {
	public static final long ACTIVITY_ID = 30L;
	public static final long ITEM_ID = 7L;
	public static final long COUPON_ID = 36L;
	public static final long USER_ID = 9L;
	public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
	public static final LocalDateTime BASE_TIME = LocalDateTime.of(2026, 12, 20, 12, 0, 0);

	public final JdbcTemplate sql;
	public final TransactionTemplate transaction;
	public final FakeSeckillRedis redis = new FakeSeckillRedis();
	public final CapturingRabbit rabbit = new CapturingRabbit();
	public final RecordingSession session = new RecordingSession();
	public final SeckillOrderServiceImpl service;
	public final SeckillOrderServiceImpl transactionalService;
	public final SeckillItemMapper itemMapper;
	public final CouponMapper couponMapper;
	public final CouponUserMapper couponUserMapper;

	public SeckillCouponFixture() {
		this(null);
	}

	public SeckillCouponFixture(CouponMapper couponMapperOverride) {
		var source = new JdbcDataSource();
		source.setURL("jdbc:h2:mem:" + UUID.randomUUID()
				+ ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=6000");
		sql = new JdbcTemplate(source);
		transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
		sql.execute("""
				CREATE TABLE seckill_activity(id BIGINT PRIMARY KEY, name VARCHAR(100), activity_type INT,
				  description VARCHAR(255), start_time TIMESTAMP, end_time TIMESTAMP, status INT, created_at TIMESTAMP, updated_at TIMESTAMP);
				CREATE TABLE seckill_item(id BIGINT PRIMARY KEY, activity_id BIGINT, item_type INT, product_id BIGINT,
				  product_spec_id BIGINT, seckill_price DECIMAL(10,2), coupon_id BIGINT, seckill_stock INT,
				  sold_count INT, per_limit INT, status INT, created_at TIMESTAMP, updated_at TIMESTAMP,
				  reservation_id VARCHAR(36), stock_settled TINYINT);
				CREATE TABLE coupon(id BIGINT PRIMARY KEY, name VARCHAR(100), coupon_type INT, discount_type INT,
				  min_amount DECIMAL(10,2), discount_amount DECIMAL(10,2), discount_rate DECIMAL(4,2), scope INT, scope_id BIGINT,
				  total INT, remained INT, per_limit INT, receive_start TIMESTAMP, receive_end TIMESTAMP,
				  receive_channel INT, valid_days INT, status INT, created_at TIMESTAMP, updated_at TIMESTAMP);
				CREATE TABLE coupon_user(id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id BIGINT, coupon_id BIGINT,
				  coupon_type INT, status INT, received_at TIMESTAMP, expire_at TIMESTAMP, used_at TIMESTAMP,
				  order_id BIGINT, order_item_id BIGINT, seckill_message_id VARCHAR(36),
				  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP);
				CREATE UNIQUE INDEX uk_coupon_user_seckill_message ON coupon_user(seckill_message_id);
				""");
		sql.update("INSERT INTO seckill_activity(id,name,activity_type,start_time,end_time,status) VALUES (?,'coupon activity',2,?,?,1)",
				ACTIVITY_ID, BASE_TIME.minusHours(2), BASE_TIME.plusHours(2));
		sql.update("INSERT INTO coupon(id,name,coupon_type,discount_type,min_amount,discount_amount,discount_rate,scope,"
						+ "total,remained,per_limit,receive_start,receive_end,receive_channel,valid_days,status) "
						+ "VALUES (?,'seckill coupon',2,1,100,20,1,1,5,5,1,?,?,3,7,1)",
				COUPON_ID, BASE_TIME.minusHours(1), BASE_TIME.plusHours(1));
		sql.update("INSERT INTO seckill_item(id,activity_id,item_type,coupon_id,seckill_stock,sold_count,per_limit,status) "
				+ "VALUES (?,?,2,?,10,0,1,1)", ITEM_ID, ACTIVITY_ID, COUPON_ID);

		var configuration = new MybatisConfiguration(new Environment("test", new SpringManagedTransactionFactory(), source));
		configuration.setMapUnderscoreToCamelCase(true);
		configuration.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor());
		for (Class<?> mapper : List.of(SeckillActivityMapper.class, SeckillItemMapper.class,
				CouponMapper.class, CouponUserMapper.class, OrderMapper.class)) {
			configuration.addMapper(mapper);
		}
		var sessionTemplate = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
		var activityMapper = sessionTemplate.getMapper(SeckillActivityMapper.class);
		itemMapper = sessionTemplate.getMapper(SeckillItemMapper.class);
		couponMapper = couponMapperOverride != null ? couponMapperOverride : sessionTemplate.getMapper(CouponMapper.class);
		couponUserMapper = sessionTemplate.getMapper(CouponUserMapper.class);

		var items = mapped(new SeckillItemServiceImpl(null, null, activityMapper, null, null, null, transaction, redis), itemMapper);
		var activities = mapped(new SeckillActivityServiceImpl(items, redis, itemMapper, null), activityMapper);
		service = new SeckillOrderServiceImpl(items, activities, null, null, null, null, null,
				couponMapper, rabbit, couponUserMapper, redis, activityMapper, null, session);
		setNow(BASE_TIME);
		var proxy = new ProxyFactory(service);
		proxy.setProxyTargetClass(true);
		proxy.addAdvice(new TransactionInterceptor(transaction.getTransactionManager(), new AnnotationTransactionAttributeSource()));
		transactionalService = (SeckillOrderServiceImpl) proxy.getProxy();
	}

	public void setNow(LocalDateTime now) {
		ReflectionTestUtils.setField(service, "clock",
				Clock.fixed(now.atZone(ZONE).toInstant(), ZONE));
	}

	public void useCouponMapper(CouponMapper mapper) {
		ReflectionTestUtils.setField(service, "couponMapper", mapper);
	}

	public void setCouponWindow(LocalDateTime start, LocalDateTime end) {
		sql.update("UPDATE coupon SET receive_start=?, receive_end=? WHERE id=?", start, end, COUPON_ID);
	}

	public void setCouponStatus(int status) {
		sql.update("UPDATE coupon SET status=? WHERE id=?", status, COUPON_ID);
	}

	public void setCouponRemained(int remained) {
		sql.update("UPDATE coupon SET remained=? WHERE id=?", remained, COUPON_ID);
	}

	public void setCouponPerLimit(int perLimit) {
		sql.update("UPDATE coupon SET per_limit=? WHERE id=?", perLimit, COUPON_ID);
	}

	public void setActivityStatus(int status) {
		sql.update("UPDATE seckill_activity SET status=? WHERE id=?", status, ACTIVITY_ID);
	}

	public void setActivityEnd(LocalDateTime end) {
		sql.update("UPDATE seckill_activity SET end_time=? WHERE id=?", end, ACTIVITY_ID);
	}

	public void setItemStatus(int status) {
		sql.update("UPDATE seckill_item SET status=? WHERE id=?", status, ITEM_ID);
	}

	public void setItemActivity(Long activityId) {
		sql.update("UPDATE seckill_item SET activity_id=? WHERE id=?", activityId, ITEM_ID);
	}

	public int couponRemained() {
		return sql.queryForObject("SELECT remained FROM coupon WHERE id=?", Integer.class, COUPON_ID);
	}

	public int couponUserCount() {
		return sql.queryForObject("SELECT COUNT(*) FROM coupon_user WHERE coupon_id=?", Integer.class, COUPON_ID);
	}

	public int couponUserCount(long userId) {
		return sql.queryForObject("SELECT COUNT(*) FROM coupon_user WHERE coupon_id=? AND user_id=?",
				Integer.class, COUPON_ID, userId);
	}

	public String redisStock() {
		return redis.strings.get(RedisSeckillConstants.SECKILL_COUPON_STOCK + ITEM_ID);
	}

	public String redisUserCount(long userId) {
		Map<String, String> hash = redis.hashes.get(RedisSeckillConstants.SECKILL_COUPON_USERS + ITEM_ID);
		return hash == null ? null : hash.get(String.valueOf(userId));
	}

	public void inTransaction(Runnable action) {
		transaction.executeWithoutResult(status -> action.run());
	}

	public Coupon coupon() {
		return couponMapper.selectById(COUPON_ID);
	}

	private static <T> T mapped(T service, Object mapper) {
		ReflectionTestUtils.setField(service, "baseMapper", mapper);
		return service;
	}

	@Override
	public void close() {
		try {
			sql.execute("SHUTDOWN");
		} catch (Exception ignored) {
		}
	}

	public static class CapturingRabbit extends RabbitMQConfig {
		public final List<CapturedSend> sends = Collections.synchronizedList(new ArrayList<>());

		@Override
		public void sendSeckillMessage(String exchange, String routingKey, Object payload, Runnable onExhausted) {
			sendSeckillMessage(exchange, routingKey, payload, onExhausted, null);
		}

		@Override
		public void sendSeckillMessage(String exchange, String routingKey, Object payload, Runnable onExhausted,
		                               BooleanSupplier deliveredCheck) {
			sends.add(new CapturedSend(exchange, routingKey, payload, onExhausted, deliveredCheck, null));
		}

		@Override
		public void sendSeckillMessageWithProbe(String exchange, String routingKey, Object payload,
		                                        Runnable onExhausted, DeliveryProbe deliveryProbe) {
			BooleanSupplier deliveredCheck = deliveryProbe == null ? null
					: () -> deliveryProbe.probe() == DeliveryState.DELIVERED;
			sends.add(new CapturedSend(exchange, routingKey, payload, onExhausted, deliveredCheck, deliveryProbe));
		}

		@Override
		public void sendOrderTimeoutMessage(Long orderId) {
		}
	}

	public record CapturedSend(String exchange, String routingKey, Object payload, Runnable onExhausted,
	                           BooleanSupplier deliveredCheck, RabbitMQConfig.DeliveryProbe probe) {
	}

	public static class RecordingSession extends CsWebSocketSessionManager {
		public final List<String> messages = Collections.synchronizedList(new ArrayList<>());
		public final List<Long> users = Collections.synchronizedList(new ArrayList<>());

		@Override
		public void sendToUser(Long userId, String message) {
			users.add(userId);
			messages.add(message);
		}
	}

	public static class FakeSeckillRedis extends RedisTemplate<String, String> {
		public final Map<String, String> strings = new ConcurrentHashMap<>();
		public final Map<String, Map<String, String>> hashes = new ConcurrentHashMap<>();

		@Override
		public Boolean hasKey(String key) {
			return strings.containsKey(key) || hashes.containsKey(key);
		}

		@Override
		public Boolean delete(String key) {
			strings.remove(key);
			hashes.remove(key);
			return true;
		}

		@Override
		public Long delete(java.util.Collection<String> keys) {
			long count = 0;
			for (String key : keys) {
				if (Boolean.TRUE.equals(delete(key))) count++;
			}
			return count;
		}

		@Override
		@SuppressWarnings("unchecked")
		public ValueOperations<String, String> opsForValue() {
			return (ValueOperations<String, String>) Proxy.newProxyInstance(ValueOperations.class.getClassLoader(),
					new Class<?>[]{ValueOperations.class}, (proxy, method, args) -> switch (method.getName()) {
						case "get" -> strings.get((String) args[0]);
						case "setIfAbsent" -> {
							if (args.length == 2) {
								yield strings.putIfAbsent((String) args[0], (String) args[1]) == null;
							}
							yield strings.putIfAbsent((String) args[0], (String) args[1]) == null;
						}
						case "set" -> {
							strings.put((String) args[0], (String) args[1]);
							yield null;
						}
						default -> throw new AssertionError(method);
					});
		}

		@Override
		@SuppressWarnings("unchecked")
		public <K, V> HashOperations<String, K, V> opsForHash() {
			return (HashOperations<String, K, V>) Proxy.newProxyInstance(HashOperations.class.getClassLoader(),
					new Class<?>[]{HashOperations.class}, (proxy, method, args) -> switch (method.getName()) {
						case "put" -> {
							hashes.computeIfAbsent((String) args[0], ignored -> new ConcurrentHashMap<>())
									.put(String.valueOf(args[1]), String.valueOf(args[2]));
							yield null;
						}
						case "get" -> {
							Map<String, String> hash = hashes.get((String) args[0]);
							yield hash == null ? null : hash.get(String.valueOf(args[1]));
						}
						case "values" -> {
							Map<String, String> hash = hashes.get((String) args[0]);
							yield hash == null ? new ArrayList<>() : new ArrayList<>(hash.values());
						}
						case "delete" -> {
							Map<String, String> hash = hashes.get((String) args[0]);
							long removed = 0;
							if (hash != null) {
								for (int i = 1; i < args.length; i++) {
									if (hash.remove(String.valueOf(args[i])) != null) removed++;
								}
							}
							yield removed;
						}
						default -> throw new AssertionError(method);
					});
		}

		@Override
		public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
			String lua = script.getScriptAsString();
			Long result;
			if (lua.contains("DECR")) {
				String stockKey = keys.get(0);
				String userKey = keys.get(1);
				String userId = String.valueOf(args[0]);
				int perLimit = Integer.parseInt(String.valueOf(args[1]));
				String stockValue = strings.get(stockKey);
				int stock = stockValue == null ? 0 : Integer.parseInt(stockValue);
				if (stock <= 0) {
					result = -1L;
				} else {
					Map<String, String> hash = hashes.computeIfAbsent(userKey, ignored -> new ConcurrentHashMap<>());
					int bought = Integer.parseInt(hash.getOrDefault(userId, "0"));
					if (bought >= perLimit) {
						result = -2L;
					} else {
						strings.put(stockKey, String.valueOf(stock - 1));
						hash.put(userId, String.valueOf(bought + 1));
						result = 1L;
					}
				}
			} else if (lua.contains("'hincrby'") && keys.size() == 4) {
				String doneKey = keys.get(0);
				String compensatedKey = keys.get(1);
				String stockKey = keys.get(2);
				String userKey = keys.get(3);
				String userId = String.valueOf(args[0]);
				if (strings.containsKey(doneKey)) {
					result = -1L;
				} else if (strings.putIfAbsent(compensatedKey, "1") != null) {
					result = 0L;
				} else {
					int stock = Integer.parseInt(strings.getOrDefault(stockKey, "0"));
					strings.put(stockKey, String.valueOf(stock + 1));
					Map<String, String> hash = hashes.computeIfAbsent(userKey, ignored -> new ConcurrentHashMap<>());
					int bought = Integer.parseInt(hash.getOrDefault(userId, "0"));
					hash.put(userId, String.valueOf(bought - 1));
					result = 1L;
				}
			} else if (lua.contains("EXPIREAT")) {
				hashes.computeIfAbsent(keys.get(0), ignored -> new ConcurrentHashMap<>())
						.put(String.valueOf(args[0]), String.valueOf(args[1]));
				result = 1L;
			} else if (lua.contains("'del'")) {
				String key = keys.get(0);
				String expected = String.valueOf(args[0]);
				if (expected.equals(strings.get(key))) {
					strings.remove(key);
					result = 1L;
				} else {
					result = 0L;
				}
			} else {
				throw new AssertionError("unexpected script: " + lua);
			}
			return script.getResultType().cast(result);
		}
	}
}
