package com.nex.nexmart.rabbit.mq.consumer;

import com.nex.nexmart.common.constant.RabbitMQConstants;
import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage;
import com.nex.nexmart.rabbit.mq.message.SeckillProductOrderMessage;
import com.nex.nexmart.service.impl.order.OrderServiceImpl;
import com.nex.nexmart.service.impl.seckill.SeckillOrderServiceImpl;
import com.nex.nexmart.support.SeckillCouponFixture;
import com.nex.nexmart.websocket.CsWebSocketSessionManager;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * OrderMQConsumer 转发确认、ACK 时机、重试/补偿与幂等回归。
 * 使用 RabbitTemplate/Channel 替身，不连接真实 RabbitMQ。
 */
class OrderMQConsumerTest {

	private static final long DELIVERY_TAG = 11L;

	private FakeOrderService orderService;
	private FakeSeckillService seckillService;
	private FakeForwardRabbit rabbit;
	private RecordingSession session;
	private RecordingChannel channel;
	private OrderMQConsumer consumer;

	@BeforeEach
	void setUp() {
		orderService = new FakeOrderService();
		seckillService = new FakeSeckillService();
		rabbit = new FakeForwardRabbit();
		session = new RecordingSession();
		channel = new RecordingChannel();
		consumer = new OrderMQConsumer(orderService, new SeckillCouponFixture.FakeSeckillRedis(),
				session, seckillService, rabbit);
		consumer.setForwardConfirmTimeoutMs(150L);
		consumer.setRequeueDelayMs(0L);
	}

	// ==================== 秒杀券 ====================

	@Test
	void couponSuccessIsAckedOnlyAfterHandlingAndNotifiesOnce() throws Exception {
		SeckillCouponMessage msg = couponMessage();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":true"));
		assertEquals(0, rabbit.sends.size());
		assertEquals(0, seckillService.compensateCalls.get());
	}

	@Test
	void paidBackClaimOnFailedForward() throws Exception {
		seckillService.couponFailure = new BusinessException("disabled");
		rabbit.mode = Mode.NACK;
		SeckillCouponMessage msg = couponMessage();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);
		assertEquals(1, seckillService.compensateCalls.get());
		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);

		// 条件恢复后重投：补偿终态必须阻止再次发券，只补未完成的失败转发与通知
		seckillService.couponFailure = null;
		rabbit.mode = Mode.ACK;
		channel.acks.clear();
		channel.nacks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 12L, null);

		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(1, seckillService.compensateCalls.get());
		assertEquals(List.of("12:false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(2, rabbit.sends.size());
		assertEquals(RabbitMQConstants.SECKILL_FAILED_EXCHANGE, rabbit.sends.get(1).exchange);
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":false"));
	}

	@Test
	void redeliveryAfterDedupBeforeCommit() throws Exception {
		SeckillCouponMessage msg = couponMessage();
		SeckillCouponFixture.FakeSeckillRedis redis = (SeckillCouponFixture.FakeSeckillRedis) getRedis();
		// 模拟旧版去重键已写入但业务尚未提交时进程中断
		redis.strings.put(RedisSeckillConstants.SECKILL_MSG_DEDUP + msg.getMessageId(), "1");

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(0, seckillService.compensateCalls.get());
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":true"));
		assertTrue(redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));
	}

	@Test
	void couponProcessingLeaseHeldByAnotherConsumerRequeuesThenRecoversAfterExpiry() throws Exception {
		SeckillCouponMessage msg = couponMessage();
		SeckillCouponFixture.FakeSeckillRedis redis = (SeckillCouponFixture.FakeSeckillRedis) getRedis();
		String processingKey = RedisSeckillConstants.SECKILL_MSG_PROCESSING + msg.getMessageId();
		redis.strings.put(processingKey, "other-consumer");

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertTrue(seckillService.couponCalls.isEmpty());
		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertTrue(session.messages.isEmpty());
		assertFalse(redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));

		// 原消费者崩溃/租约到期后，新消费者可以恢复处理且只发一次
		redis.strings.remove(processingKey);
		channel.nacks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 12L, null);

		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(List.of("12:false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":true"));
		assertTrue(redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));
		assertFalse(redis.strings.containsKey(processingKey), "lease must be released after success");
	}

	@Test
	void couponDuplicateKeyWithIssuedRecordIsTreatedAsSuccess() throws Exception {
		seckillService.couponDuplicateKey = true;
		seckillService.couponIssuedResult = true;
		SeckillCouponMessage msg = couponMessage();
		SeckillCouponFixture.FakeSeckillRedis redis = (SeckillCouponFixture.FakeSeckillRedis) getRedis();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(0, seckillService.compensateCalls.get());
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertTrue(rabbit.sends.isEmpty());
		// 另一消费者已发券并负责成功通知，本次不重复通知也不发失败通知
		assertTrue(session.messages.isEmpty());
		assertTrue(redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));
		assertFalse(redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_PROCESSING + msg.getMessageId()));
	}

	@Test
	void couponDuplicateKeyWithoutIssuedRecordFollowsTransientRetry() throws Exception {
		seckillService.couponDuplicateKey = true;
		seckillService.couponIssuedResult = false;
		SeckillCouponMessage msg = couponMessage();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(0, seckillService.compensateCalls.get());
		assertEquals(1, rabbit.sends.size());
		assertEquals(RabbitMQConstants.SECKILL_RETRY_EXCHANGE, rabbit.sends.get(0).exchange);
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(session.messages.isEmpty());
	}

	@Test
	void couponTransientFailureReleasesLeaseForRedelivery() throws Exception {
		seckillService.couponFailure = new RuntimeException("db timeout");
		SeckillCouponMessage msg = couponMessage();
		SeckillCouponFixture.FakeSeckillRedis redis = (SeckillCouponFixture.FakeSeckillRedis) getRedis();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertFalse(redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_PROCESSING + msg.getMessageId()));
		assertFalse(redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()));
	}

	@Test
	void couponTransientFailureForwardsRetryWithConfirmThenAcks() throws Exception {
		seckillService.couponFailure = new RuntimeException("db timeout");
		SeckillCouponMessage msg = couponMessage();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, rabbit.sends.size());
		Forward retry = rabbit.sends.get(0);
		assertEquals(RabbitMQConstants.SECKILL_RETRY_EXCHANGE, retry.exchange);
		assertEquals(RabbitMQConstants.SECKILL_COUPON_ORDER_RETRY_ROUTING_KEY, retry.routingKey);
		assertSame(msg, retry.payload);
		assertEquals(1, retry.header(RabbitMQConstants.MQ_RETRY_COUNT_HEADER));
		assertEquals("db timeout", retry.header("x-failure-reason"));
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(0, seckillService.compensateCalls.get());
		assertTrue(session.messages.isEmpty());
	}

	@Test
	void couponRetryForwardNackRequeuesOriginalAndKeepsMessageRecoverable() throws Exception {
		seckillService.couponFailure = new RuntimeException("db timeout");
		rabbit.mode = Mode.NACK;
		SeckillCouponFixture.FakeSeckillRedis redis =
				(SeckillCouponFixture.FakeSeckillRedis) getRedis();
		SeckillCouponMessage msg = couponMessage();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertFalse(Boolean.TRUE.equals(redis.hasKey(RedisSeckillConstants.SECKILL_MSG_DEDUP + msg.getMessageId())));
		assertEquals(0, seckillService.compensateCalls.get());
		assertTrue(session.messages.isEmpty());
	}

	@Test
	void couponRetryForwardReturnedRequeuesOriginal() throws Exception {
		seckillService.couponFailure = new RuntimeException("db timeout");
		rabbit.mode = Mode.RETURNED;

		consumer.handleSeckillCouponOrder(couponMessage(), channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
	}

	@Test
	void couponRetryForwardTimeoutRequeuesOriginal() throws Exception {
		seckillService.couponFailure = new RuntimeException("db timeout");
		rabbit.mode = Mode.TIMEOUT;

		consumer.handleSeckillCouponOrder(couponMessage(), channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
	}

	@Test
	void couponRetryForwardExceptionRequeuesOriginal() throws Exception {
		seckillService.couponFailure = new RuntimeException("db timeout");
		rabbit.mode = Mode.THROW;

		consumer.handleSeckillCouponOrder(couponMessage(), channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
	}

	@Test
	void couponDeterministicBusinessFailureCompensatesImmediatelyWithoutRetry() throws Exception {
		seckillService.couponFailure = new BusinessException("优惠券领取已截止");
		SeckillCouponMessage msg = couponMessage();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, seckillService.compensateCalls.get());
		assertEquals(1, seckillService.abortedCalls.get());
		assertEquals(1, rabbit.sends.size());
		Forward failed = rabbit.sends.get(0);
		assertEquals(RabbitMQConstants.SECKILL_FAILED_EXCHANGE, failed.exchange);
		assertEquals(RabbitMQConstants.SECKILL_COUPON_ORDER_FAILED_ROUTING_KEY, failed.routingKey);
		assertEquals(0, failed.header(RabbitMQConstants.MQ_RETRY_COUNT_HEADER));
		assertEquals("优惠券领取已截止", failed.header("x-failure-reason"));
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":false"));
	}

	@Test
	void couponExhaustedFailureSkipsNoticeWhenCouponAlreadyIssued() throws Exception {
		seckillService.couponFailure = new RuntimeException("db timeout");
		seckillService.compensateShouldNotify = false;
		SeckillCouponMessage msg = couponMessage();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, 3);

		assertEquals(1, seckillService.compensateCalls.get());
		assertTrue(rabbit.sends.isEmpty());
		assertEquals(0, seckillService.abortedCalls.get());
		assertTrue(session.messages.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
	}

	@Test
	void couponCompensationExceptionRequeuesWithoutAckOrNotice() throws Exception {
		seckillService.couponFailure = new BusinessException("券库存不足");
		seckillService.compensateFailure = new RuntimeException("redis down");

		consumer.handleSeckillCouponOrder(couponMessage(), channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertTrue(rabbit.sends.isEmpty());
		assertTrue(session.messages.isEmpty());
		assertEquals(0, seckillService.abortedCalls.get());
	}

	@Test
	void couponFailedForwardUnconfirmedKeepsTerminalStateThenCompletesOnRedelivery() throws Exception {
		seckillService.couponFailure = new BusinessException("优惠券领取已截止");
		rabbit.mode = Mode.NACK;
		SeckillCouponMessage msg = couponMessage();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		// 补偿成功后立即保留终止标记，转发失败也不回退
		assertEquals(1, seckillService.compensateCalls.get());
		assertEquals(1, seckillService.abortedCalls.get());
		assertTrue(session.messages.isEmpty());
		// 重投只补未完成的失败转发与通知，不再调用发券业务
		rabbit.mode = Mode.ACK;
		channel.acks.clear();
		channel.nacks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 12L, null);
		assertEquals(List.of("12:false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(1, seckillService.compensateCalls.get());
		assertEquals(1, seckillService.abortedCalls.get());
		assertEquals(2, rabbit.sends.size());
		assertEquals(RabbitMQConstants.SECKILL_FAILED_EXCHANGE, rabbit.sends.get(1).exchange);
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":false"));
		// 再次重投：失败转发已完成，直接 ACK 跳过
		channel.acks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 13L, null);
		assertEquals(List.of("13:false"), channel.acks);
		assertEquals(2, rabbit.sends.size());
		assertEquals(1, session.messages.size());
		assertEquals(1, seckillService.couponCalls.size());
	}

	@Test
	void couponFailureNotificationGuardSuppressesDuplicateNotice() throws Exception {
		seckillService.couponFailure = new BusinessException("优惠券领取已截止");
		seckillService.claimNotificationResult = false;

		consumer.handleSeckillCouponOrder(couponMessage(), channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, rabbit.sends.size());
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(session.messages.isEmpty());
	}

	@Test
	void couponDuplicateMessageIsSkippedAndAcked() throws Exception {
		SeckillCouponMessage msg = couponMessage();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);
		channel.acks.clear();

		consumer.handleSeckillCouponOrder(msg, channel.proxy, 12L, null);

		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(List.of("12:false"), channel.acks);
		assertEquals(1, session.messages.size());
		assertTrue(channel.nacks.isEmpty());
	}

	@Test
	void couponAbortedMessageSkipsBusinessAndCompletesFailedForwardOnce() throws Exception {
		SeckillCouponMessage msg = couponMessage();
		SeckillCouponFixture.FakeSeckillRedis redis =
				(SeckillCouponFixture.FakeSeckillRedis) getRedis();
		redis.strings.put(RedisSeckillConstants.SECKILL_MSG_ABORTED + msg.getMessageId(), "1");

		consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertTrue(seckillService.couponCalls.isEmpty());
		assertEquals(0, seckillService.compensateCalls.get());
		assertEquals(1, rabbit.sends.size());
		assertEquals(RabbitMQConstants.SECKILL_FAILED_EXCHANGE, rabbit.sends.get(0).exchange);
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":false"));
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);

		// 失败转发与通知已完成，再次重投直接 ACK 跳过
		channel.acks.clear();
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 12L, null);
		assertEquals(List.of("12:false"), channel.acks);
		assertEquals(1, rabbit.sends.size());
		assertEquals(1, session.messages.size());
		assertTrue(seckillService.couponCalls.isEmpty());
	}

	@Test
	void couponRedisDedupFailureRequeuesWithoutProcessing() throws Exception {
		SeckillOrderServiceImpl failing = new FakeSeckillService();
		SeckillCouponFixture.FakeSeckillRedis brokenRedis =
				new SeckillCouponFixture.FakeSeckillRedis() {
					@Override
					@SuppressWarnings("unchecked")
					public ValueOperations<String, String> opsForValue() {
						throw new RuntimeException("redis down");
					}
				};
		OrderMQConsumer local = new OrderMQConsumer(orderService, brokenRedis, session, failing, rabbit);
		local.setRequeueDelayMs(0L);

		local.handleSeckillCouponOrder(couponMessage(), channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertTrue(rabbit.sends.isEmpty());
	}

	@Test
	void couponAckFailureAfterCommitRedeliverySkipsWithoutSecondDeductOrOppositeNotice() throws Exception {
		SeckillCouponMessage msg = couponMessage();
		channel.failNextAck = true;

		assertThrows(IOException.class,
				() -> consumer.handleSeckillCouponOrder(msg, channel.proxy, DELIVERY_TAG, null));
		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":true"));

		// Broker 重投同一条消息：去重命中，只能 ACK 跳过，不得再次扣减或发送失败通知
		channel.failNextAck = false;
		consumer.handleSeckillCouponOrder(msg, channel.proxy, 12L, null);
		assertEquals(1, seckillService.couponCalls.size());
		assertEquals(List.of("12:false"), channel.acks);
		assertEquals(1, session.messages.size());
		assertEquals(0, seckillService.compensateCalls.get());
	}

	@Test
	void couponSuccessNotificationFailureDoesNotBlockAck() throws Exception {
		ThrowingSession throwing = new ThrowingSession();
		OrderMQConsumer local = new OrderMQConsumer(orderService,
				new SeckillCouponFixture.FakeSeckillRedis(), throwing, seckillService, rabbit);

		local.handleSeckillCouponOrder(couponMessage(), channel.proxy, DELIVERY_TAG, null);

		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
	}

	// ==================== 秒杀商品 ====================

	@Test
	void productSuccessAcksAndNotifies() throws Exception {
		consumer.handleSeckillProductOrder(productMessage(), channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, seckillService.productCalls.size());
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":true"));
	}

	@Test
	void productTransientFailureForwardsRetryAfterConfirmThenAcks() throws Exception {
		seckillService.productFailure = new RuntimeException("lock timeout");
		SeckillProductOrderMessage msg = productMessage();

		consumer.handleSeckillProductOrder(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, rabbit.sends.size());
		Forward retry = rabbit.sends.get(0);
		assertEquals(RabbitMQConstants.SECKILL_RETRY_EXCHANGE, retry.exchange);
		assertEquals(RabbitMQConstants.SECKILL_PRODUCT_ORDER_RETRY_ROUTING_KEY, retry.routingKey);
		assertSame(msg, retry.payload);
		assertEquals(1, retry.header(RabbitMQConstants.MQ_RETRY_COUNT_HEADER));
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertEquals(0, seckillService.releaseCalls.get());
	}

	@Test
	void productRetryForwardNackRequeuesOriginalWithoutCompensation() throws Exception {
		seckillService.productFailure = new RuntimeException("lock timeout");
		rabbit.mode = Mode.NACK;

		consumer.handleSeckillProductOrder(productMessage(), channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertEquals(0, seckillService.releaseCalls.get());
		assertTrue(session.messages.isEmpty());
	}

	@Test
	void productRetryExhaustedReleasesClaimThenPublishesFailedThenAcksAndNotifies() throws Exception {
		seckillService.productFailure = new RuntimeException("stock lock timeout");
		SeckillProductOrderMessage msg = productMessage();

		consumer.handleSeckillProductOrder(msg, channel.proxy, DELIVERY_TAG, 3);

		assertEquals(1, seckillService.releaseCalls.get());
		assertEquals(1, rabbit.sends.size());
		Forward failed = rabbit.sends.get(0);
		assertEquals(RabbitMQConstants.SECKILL_FAILED_EXCHANGE, failed.exchange);
		assertEquals(RabbitMQConstants.SECKILL_PRODUCT_ORDER_FAILED_ROUTING_KEY, failed.routingKey);
		assertEquals(3, failed.header(RabbitMQConstants.MQ_RETRY_COUNT_HEADER));
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertEquals(1, session.messages.size());
		assertTrue(session.messages.get(0).contains("\"success\":false"));
	}

	@Test
	void productReleaseClaimFailureRequeuesWithoutFailedPublishOrNotice() throws Exception {
		seckillService.productFailure = new RuntimeException("stock lock timeout");
		seckillService.releaseFailure = new RuntimeException("redis down");

		consumer.handleSeckillProductOrder(productMessage(), channel.proxy, DELIVERY_TAG, 3);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertTrue(rabbit.sends.isEmpty());
		assertTrue(session.messages.isEmpty());
	}

	@Test
	void productFailedForwardUnconfirmedRequeuesWithoutNotice() throws Exception {
		seckillService.productFailure = new RuntimeException("stock lock timeout");
		rabbit.mode = Mode.RETURNED;

		consumer.handleSeckillProductOrder(productMessage(), channel.proxy, DELIVERY_TAG, 3);

		assertEquals(1, seckillService.releaseCalls.get());
		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
		assertTrue(session.messages.isEmpty());
	}

	// ==================== 订单超时 ====================

	@Test
	void orderTimeoutSuccessAcks() throws Exception {
		consumer.handleOrderTimeout(timeoutMessage(88L), channel.proxy, DELIVERY_TAG, null);

		assertEquals(List.of(88L), orderService.cancelled);
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
		assertTrue(rabbit.sends.isEmpty());
	}

	@Test
	void orderTimeoutFailureForwardsRetryAfterConfirmThenAcks() throws Exception {
		orderService.failure = new RuntimeException("db busy");
		Map<String, Object> msg = timeoutMessage(88L);

		consumer.handleOrderTimeout(msg, channel.proxy, DELIVERY_TAG, null);

		assertEquals(1, rabbit.sends.size());
		Forward retry = rabbit.sends.get(0);
		assertEquals(RabbitMQConstants.ORDER_TIMEOUT_RETRY_EXCHANGE, retry.exchange);
		assertEquals(RabbitMQConstants.ORDER_TIMEOUT_RETRY_ROUTING_KEY, retry.routingKey);
		assertSame(msg, retry.payload);
		assertEquals(1, retry.header(RabbitMQConstants.MQ_RETRY_COUNT_HEADER));
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
		assertTrue(channel.nacks.isEmpty());
	}

	@Test
	void orderTimeoutRetryForwardUnconfirmedRequeuesOriginal() throws Exception {
		orderService.failure = new RuntimeException("db busy");
		rabbit.mode = Mode.NACK;

		consumer.handleOrderTimeout(timeoutMessage(88L), channel.proxy, DELIVERY_TAG, null);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
	}

	@Test
	void orderTimeoutExhaustedForwardsFailedAfterConfirmThenAcks() throws Exception {
		orderService.failure = new RuntimeException("db busy");
		Map<String, Object> msg = timeoutMessage(88L);

		consumer.handleOrderTimeout(msg, channel.proxy, DELIVERY_TAG, 3);

		assertEquals(1, rabbit.sends.size());
		Forward failed = rabbit.sends.get(0);
		assertEquals(RabbitMQConstants.ORDER_TIMEOUT_FAILED_EXCHANGE, failed.exchange);
		assertEquals(RabbitMQConstants.ORDER_TIMEOUT_FAILED_ROUTING_KEY, failed.routingKey);
		assertEquals(3, failed.header(RabbitMQConstants.MQ_RETRY_COUNT_HEADER));
		assertEquals(List.of(DELIVERY_TAG + ":false"), channel.acks);
	}

	@Test
	void orderTimeoutExhaustedForwardUnconfirmedRequeuesOriginal() throws Exception {
		orderService.failure = new RuntimeException("db busy");
		rabbit.mode = Mode.TIMEOUT;

		consumer.handleOrderTimeout(timeoutMessage(88L), channel.proxy, DELIVERY_TAG, 3);

		assertTrue(channel.acks.isEmpty());
		assertEquals(List.of(DELIVERY_TAG + ":false:true"), channel.nacks);
	}

	// ==================== 夹具 ====================

	private Object getRedis() {
		return org.springframework.test.util.ReflectionTestUtils.getField(consumer, "redisTemplate");
	}

	private static SeckillCouponMessage couponMessage() {
		SeckillCouponMessage msg = new SeckillCouponMessage();
		msg.setMessageId(UUID.randomUUID().toString());
		msg.setUserId(9L);
		msg.setSeckillItemId(7L);
		return msg;
	}

	private static SeckillProductOrderMessage productMessage() {
		SeckillProductOrderMessage msg = new SeckillProductOrderMessage();
		msg.setMessageId(UUID.randomUUID().toString());
		msg.setUserId(9L);
		msg.setSeckillItemId(7L);
		msg.setActivityId(30L);
		msg.setReservationId("reservation-1");
		return msg;
	}

	private static Map<String, Object> timeoutMessage(long orderId) {
		Map<String, Object> msg = new HashMap<>();
		msg.put("orderId", orderId);
		return msg;
	}

	private enum Mode {ACK, NACK, RETURNED, TIMEOUT, THROW}

	private record Forward(String exchange, String routingKey, Object payload,
	                       Map<String, Object> headers) {
		Object header(String name) {
			return headers.get(name);
		}
	}

	private static final class FakeForwardRabbit extends RabbitTemplate {
		final List<Forward> sends = Collections.synchronizedList(new ArrayList<>());
		volatile Mode mode = Mode.ACK;

		@Override
		public void convertAndSend(String exchange, String routingKey, Object object,
		                           MessagePostProcessor messagePostProcessor, CorrelationData correlationData) {
			Message processed = messagePostProcessor.postProcessMessage(
					new Message(new byte[0], new MessageProperties()));
			Map<String, Object> headers = new HashMap<>(processed.getMessageProperties().getHeaders());
			sends.add(new Forward(exchange, routingKey, object, headers));
			switch (mode) {
				case ACK -> correlationData.getFuture()
						.complete(new CorrelationData.Confirm(true, null));
				case NACK -> correlationData.getFuture()
						.complete(new CorrelationData.Confirm(false, "broker nack"));
				case RETURNED -> {
					correlationData.setReturned(new ReturnedMessage(processed, 312, "NO_ROUTE", exchange, routingKey));
					correlationData.getFuture().complete(new CorrelationData.Confirm(true, null));
				}
				case TIMEOUT -> {
					// 不完成 future，等待超时
				}
				case THROW -> throw new AmqpException("connection refused");
			}
		}
	}

	private static final class FakeOrderService extends OrderServiceImpl {
		final List<Long> cancelled = Collections.synchronizedList(new ArrayList<>());
		volatile RuntimeException failure;

		FakeOrderService() {
			super(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
		}

		@Override
		public void cancelOrderByTimeout(Long orderId) {
			cancelled.add(orderId);
			if (failure != null) {
				throw failure;
			}
		}
	}

	private static final class FakeSeckillService extends SeckillOrderServiceImpl {
		final List<SeckillCouponMessage> couponCalls = Collections.synchronizedList(new ArrayList<>());
		final List<SeckillProductOrderMessage> productCalls = Collections.synchronizedList(new ArrayList<>());
		final AtomicInteger compensateCalls = new AtomicInteger();
		final AtomicInteger abortedCalls = new AtomicInteger();
		final AtomicInteger releaseCalls = new AtomicInteger();
		final AtomicInteger notificationClaims = new AtomicInteger();
		volatile RuntimeException couponFailure;
		volatile RuntimeException productFailure;
		volatile RuntimeException compensateFailure;
		volatile RuntimeException releaseFailure;
		volatile boolean compensateShouldNotify = true;
		volatile boolean claimNotificationResult = true;
		volatile boolean couponDuplicateKey;
		volatile boolean couponIssuedResult;

		FakeSeckillService() {
			super(null, null, null, null, null, null, null, null, null, null, null, null, null, null);
		}

		@Override
		public void createCouponOrderAsync(Long userId, Long seckillItemId) {
			createCouponOrderAsync(userId, seckillItemId, null);
		}

		@Override
		public void createCouponOrderAsync(Long userId, Long seckillItemId, String messageId) {
			SeckillCouponMessage call = new SeckillCouponMessage();
			call.setUserId(userId);
			call.setSeckillItemId(seckillItemId);
			call.setMessageId(messageId);
			couponCalls.add(call);
			if (couponDuplicateKey) {
				throw new org.springframework.dao.DuplicateKeyException("duplicate seckill_message_id");
			}
			if (couponFailure != null) {
				throw couponFailure;
			}
		}

		@Override
		public boolean couponIssuedForMessage(String messageId) {
			return couponIssuedResult;
		}

		@Override
		public void createProductOrderAsync(SeckillProductOrderMessage msg) {
			productCalls.add(msg);
			if (productFailure != null) {
				throw productFailure;
			}
		}

		@Override
		public boolean compensateCouponClaim(SeckillCouponMessage msg) {
			compensateCalls.incrementAndGet();
			if (compensateFailure != null) {
				throw compensateFailure;
			}
			return compensateShouldNotify;
		}

		@Override
		public void markCouponAborted(SeckillCouponMessage msg) {
			abortedCalls.incrementAndGet();
		}

		@Override
		public boolean claimCouponFailureNotification(SeckillCouponMessage msg) {
			notificationClaims.incrementAndGet();
			return claimNotificationResult;
		}

		@Override
		public void releaseProductClaim(SeckillProductOrderMessage msg) {
			releaseCalls.incrementAndGet();
			if (releaseFailure != null) {
				throw releaseFailure;
			}
		}
	}

	private static final class RecordingSession extends CsWebSocketSessionManager {
		final List<String> messages = Collections.synchronizedList(new ArrayList<>());

		@Override
		public void sendToUser(Long userId, String message) {
			messages.add(message);
		}
	}

	private static final class ThrowingSession extends CsWebSocketSessionManager {
		@Override
		public void sendToUser(Long userId, String message) {
			throw new RuntimeException("session closed");
		}
	}

	private static final class RecordingChannel {
		final List<String> acks = Collections.synchronizedList(new ArrayList<>());
		final List<String> nacks = Collections.synchronizedList(new ArrayList<>());
		volatile boolean failNextAck;
		final Channel proxy = (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(),
				new Class<?>[]{Channel.class}, (p, method, args) -> switch (method.getName()) {
					case "basicAck" -> {
						if (failNextAck) {
							failNextAck = false;
							throw new IOException("channel closed before ack");
						}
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
