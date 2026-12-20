package com.nex.nexmart.service.impl.seckill;

import com.nex.nexmart.common.constant.RabbitMQConstants;
import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.coupon.CouponUser;
import com.nex.nexmart.rabbit.mq.consumer.OrderMQConsumer;
import com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage;
import com.nex.nexmart.support.SeckillCouponFixture;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 券消费恢复/幂等集成回归：真实 H2 Mapper + 真实 SeckillOrderServiceImpl 事务 + Redis/RabbitMQ 替身。
 */
class SeckillCouponConsumerRecoveryTest {

	private static final long DELIVERY_TAG = 21L;

	private SeckillCouponFixture fx;
	private FakeForwardRabbit rabbit;
	private RecordingChannel channel;
	private OrderMQConsumer consumer;

	@BeforeEach
	void setUp() {
		fx = new SeckillCouponFixture();
		rabbit = new FakeForwardRabbit();
		channel = new RecordingChannel();
		consumer = new OrderMQConsumer(null, fx.redis, fx.session, fx.transactionalService, rabbit);
		ReflectionTestUtils.setField(consumer, "forwardConfirmTimeoutMs", 150L);
		ReflectionTestUtils.setField(consumer, "requeueDelayMs", 0L);
	}

	@AfterEach
	void tearDown() {
		fx.close();
	}

	@Test
	void legacyDedupWithoutCommitIsRecoveredAndIssuedOnce() throws Exception {
		SeckillCouponMessage msg = enterCouponOrder();
		fx.redis.strings.put(RedisSeckillConstants.SECKILL_MSG_DEDUP + msg.getMessageId(), "1");

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));
		assertEquals(msg.getMessageId(), fx.sql.queryForObject(
				"SELECT seckill_message_id FROM coupon_user WHERE user_id=? AND coupon_id=?",
				String.class, SeckillCouponFixture.USER_ID, SeckillCouponFixture.COUPON_ID));
		assertEquals("4", fx.redisStock());
		assertEquals("1", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertTrue(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));
		assertFalse(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_PROCESSING + msg.getMessageId()));
		assertEquals(1, fx.session.messages.size());
		assertTrue(fx.session.messages.get(0).contains("\"success\":true"));
		assertTrue(rabbit.sends.isEmpty());

		// 已成功重投：直接 ACK 跳过，不重复发券或通知
		channel.acks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 22L, null);
		assertEquals(List.of("22:false"), channel.acks);
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));
		assertEquals(1, fx.session.messages.size());
		assertTrue(rabbit.sends.isEmpty());
	}

	@Test
	void dbCommittedButDoneMarkerLostIsIdempotentAndNotCompensated() throws Exception {
		SeckillCouponMessage msg = enterCouponOrder();
		// 模拟业务事务已提交，但写 Redis 成功标记前进程中断
		fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID, msg.getMessageId()));
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));
		assertFalse(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));

		// 成功标记丢失时补偿也必须识别数据库已发券，不得回补 Redis 名额
		assertFalse(fx.transactionalService.compensateCouponClaim(msg));
		assertEquals("4", fx.redisStock());
		assertEquals("1", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertFalse(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_COMPENSATED + msg.getMessageId()));

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(4, fx.couponRemained(), "redelivery must not deduct coupon stock again");
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));
		assertEquals("4", fx.redisStock());
		assertEquals("1", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertTrue(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));
		assertEquals(1, fx.session.messages.size());
		assertTrue(fx.session.messages.get(0).contains("\"success\":true"));
		assertTrue(rabbit.sends.isEmpty());
	}

	@Test
	void compensatedTerminalBlocksReissueAfterConditionRecovers() throws Exception {
		SeckillCouponMessage msg = enterCouponOrder();
		fx.setCouponStatus(0);
		rabbit.mode = Mode.NACK;

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertEquals(5, fx.couponRemained());
		assertEquals(0, fx.couponUserCount());
		assertEquals("5", fx.redisStock());
		assertEquals("0", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertTrue(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_COMPENSATED + msg.getMessageId()));
		assertTrue(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_ABORTED + msg.getMessageId()));
		assertTrue(fx.session.messages.isEmpty());
		assertEquals(1, rabbit.sends.size());
		assertEquals(RabbitMQConstants.SECKILL_FAILED_EXCHANGE, rabbit.sends.get(0).exchange);

		// 条件恢复后重投：终态阻止再次发券，只补失败转发和通知
		fx.setCouponStatus(1);
		rabbit.mode = Mode.ACK;
		channel.acks.clear();
		channel.nacks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 22L, null);

		assertEquals(List.of("22:false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(5, fx.couponRemained(), "compensated message must never issue coupon again");
		assertEquals(0, fx.couponUserCount());
		assertEquals("5", fx.redisStock());
		assertEquals("0", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertEquals(2, rabbit.sends.size());
		assertEquals(RabbitMQConstants.SECKILL_FAILED_EXCHANGE, rabbit.sends.get(1).exchange);
		assertEquals(1, fx.session.messages.size());
		assertTrue(fx.session.messages.get(0).contains("\"success\":false"));

		// 再次重投直接 ACK 跳过
		channel.acks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 23L, null);
		assertEquals(List.of("23:false"), channel.acks);
		assertEquals(2, rabbit.sends.size());
		assertEquals(1, fx.session.messages.size());
		assertEquals(0, fx.couponUserCount());

		// 即使迟到消费者绕过消息状态直接调用发券，也被补偿终态拒绝
		assertThrows(BusinessException.class, () -> fx.inTransaction(() ->
				fx.transactionalService.createCouponOrderAsync(
						SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID, msg.getMessageId())));
		assertEquals(5, fx.couponRemained());
		assertEquals(0, fx.couponUserCount());
	}

	@Test
	void duplicateMessageIdInsertIsRejectedByUniqueIndex() {
		SeckillCouponMessage msg = enterCouponOrder();
		fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID, msg.getMessageId()));

		CouponUser duplicate = new CouponUser();
		duplicate.setUserId(SeckillCouponFixture.USER_ID);
		duplicate.setCouponId(SeckillCouponFixture.COUPON_ID);
		duplicate.setCouponType(2);
		duplicate.setStatus(0);
		duplicate.setExpireAt(SeckillCouponFixture.BASE_TIME.plusDays(7));

		assertThrows(DataIntegrityViolationException.class, () ->
				fx.couponUserMapper.insertSeckillCouponUser(duplicate, msg.getMessageId()));
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));
	}

	private SeckillCouponMessage enterCouponOrder() {
		fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID);
		assertEquals(1, fx.rabbit.sends.size());
		return (SeckillCouponMessage) fx.rabbit.sends.get(0).payload();
	}

	private enum Mode {ACK, NACK, RETURNED, TIMEOUT, THROW}

	private record Forward(String exchange, String routingKey, Object payload) {
	}

	private static final class FakeForwardRabbit extends RabbitTemplate {
		final List<Forward> sends = Collections.synchronizedList(new ArrayList<>());
		volatile Mode mode = Mode.ACK;

		@Override
		public void convertAndSend(String exchange, String routingKey, Object object,
		                           MessagePostProcessor messagePostProcessor, CorrelationData correlationData) {
			Message processed = messagePostProcessor.postProcessMessage(
					new Message(new byte[0], new MessageProperties()));
			sends.add(new Forward(exchange, routingKey, object));
			switch (mode) {
				case ACK -> correlationData.getFuture().complete(new CorrelationData.Confirm(true, null));
				case NACK -> correlationData.getFuture().complete(new CorrelationData.Confirm(false, "broker nack"));
				case RETURNED -> {
					correlationData.setReturned(new ReturnedMessage(processed, 312, "NO_ROUTE", exchange, routingKey));
					correlationData.getFuture().complete(new CorrelationData.Confirm(true, null));
				}
				case TIMEOUT -> {
				}
				case THROW -> throw new AmqpException("connection refused");
			}
		}
	}

	private static final class RecordingChannel {
		final List<String> acks = Collections.synchronizedList(new ArrayList<>());
		final List<String> nacks = Collections.synchronizedList(new ArrayList<>());
		final Channel proxy = (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(),
				new Class<?>[]{Channel.class}, (p, method, args) -> switch (method.getName()) {
					case "basicAck" -> {
						acks.add(args[0] + ":" + args[1]);
						yield null;
					}
					case "basicNack" -> {
						nacks.add(args[0] + ":" + args[1] + ":" + args[2]);
						yield null;
					}
					case "toString" -> "RecordingChannel";
					case "hashCode" -> System.identityHashCode(p);
					case "equals" -> p == args[0];
					default -> throw new AssertionError("unexpected channel call: " + method.getName());
				});
	}
}
