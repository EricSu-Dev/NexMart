package com.nex.nexmart.config;

import com.nex.nexmart.rabbit.mq.message.SeckillProductOrderMessage;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class RabbitMQConfigPublishReliabilityTest {

	private ScheduledThreadPoolExecutor executor;
	private RabbitMQConfig config;
	private FakeTemplate template;

	@BeforeEach
	void setUp() {
		executor = new ScheduledThreadPoolExecutor(2, r -> {
			Thread t = new Thread(r, "mq-test");
			t.setDaemon(true);
			return t;
		});
		config = new RabbitMQConfig(executor, 20L, 80L, 40L);
		template = new FakeTemplate();
		ReflectionTestUtils.setField(config, "rabbitTemplate", template);
	}

	@AfterEach
	void tearDown() {
		executor.shutdownNow();
	}

	@Test
	void initialSyncFailureFastFailsSeckillAndCleansOrderTimeoutPending() {
		SeckillProductOrderMessage payload = productMessage();
		AtomicInteger exhausted = new AtomicInteger();
		template.failAll = true;

		assertThrows(AmqpException.class, () -> config.sendSeckillMessage(
				"seckill.order.exchange", "seckill.product.order.routing.key", payload, exhausted::incrementAndGet));
		assertEquals(1, exhausted.get());
		assertEquals(0, config.pendingAttemptCount());

		assertThrows(AmqpException.class, () -> config.sendOrderTimeoutMessage(1L));
		assertEquals(0, config.pendingAttemptCount());
		assertEquals(1, exhausted.get());
	}

	@Test
	void nackThenScheduledRetrySyncExceptionContinuesBoundedRetriesAndCompensatesOnce() {
		SeckillProductOrderMessage payload = productMessage();
		AtomicInteger exhausted = new AtomicInteger();
		// 首次成功，之后每次定时重发都同步抛连接异常
		template.failFromAttempt = 1;

		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				payload, exhausted::incrementAndGet);
		assertEquals(1, template.attempts.get());
		assertEquals(1, template.sent.size());
		String firstAttempt = template.attemptIds.get(0);

		config.handlePublisherConfirm(new CorrelationData(firstAttempt), false, "broker nack");

		waitUntil(() -> exhausted.get() == 1 && config.pendingAttemptCount() == 0, 4000);
		assertEquals(1, exhausted.get());
		assertEquals(0, config.pendingAttemptCount());
		// 首次 + 3 次重试，共 4 次发布尝试；全部使用同一业务消息对象
		assertEquals(4, template.attempts.get());
		assertEquals(4, template.attemptIds.stream().distinct().count());
		assertSame(payload, template.sent.get(0).payload());
		// 迟到确认/重复 nack 不再影响已终止消息
		config.handlePublisherConfirm(new CorrelationData(firstAttempt), true, null);
		config.handlePublisherConfirm(new CorrelationData(firstAttempt), false, "duplicate");
		assertEquals(1, exhausted.get());
		assertEquals(4, template.attempts.get());
	}

	@Test
	void nackThenConnectionExceptionThenRecoveryAckStopsWithoutCompensation() {
		SeckillProductOrderMessage payload = productMessage();
		AtomicInteger exhausted = new AtomicInteger();
		// 首次成功；第1次定时重发同步异常；第2次定时重发成功
		template.failFromAttempt = 1;
		template.failUntilAttempt = 2;

		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				payload, exhausted::incrementAndGet);
		String firstAttempt = template.sent.get(0).attemptId();
		config.handlePublisherConfirm(new CorrelationData(firstAttempt), false, "broker nack");

		waitUntil(() -> template.sent.size() == 2, 3000);
		assertEquals(3, template.attempts.get());
		String recoveredAttempt = template.sent.get(1).attemptId();
		assertNotEquals(firstAttempt, recoveredAttempt);

		config.handlePublisherConfirm(new CorrelationData(recoveredAttempt), true, null);
		assertEquals(0, exhausted.get());
		assertEquals(0, config.pendingAttemptCount());
		assertEquals(3, template.attempts.get());
		assertSame(payload, template.sent.get(1).payload());
	}

	@Test
	void unroutableReturnRetriesThenExhaustsAndLateAckIsIgnored() {
		AtomicInteger exhausted = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), exhausted::incrementAndGet);

		for (int i = 0; i < 4; i++) {
			final int index = i;
			waitUntil(() -> template.sent.size() == index + 1, 3000);
			String attemptId = template.sent.get(i).attemptId();
			config.handleReturnedMessage(returned(attemptId));
			// Broker 对已退回消息仍会返回 ack，必须被忽略而不是重复调度
			config.handlePublisherConfirm(new CorrelationData(attemptId), true, null);
		}

		waitUntil(() -> exhausted.get() == 1 && config.pendingAttemptCount() == 0, 4000);
		assertEquals(1, exhausted.get());
		assertEquals(0, config.pendingAttemptCount());
		assertEquals(4, template.attempts.get());
		config.handlePublisherConfirm(new CorrelationData(template.sent.get(0).attemptId()), true, null);
		assertEquals(1, exhausted.get());
	}

	@Test
	void schedulerRejectionTerminatesWithoutInfiniteRetry() {
		ScheduledThreadPoolExecutor rejecting = new ScheduledThreadPoolExecutor(1) {
			@Override
			public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
				throw new RejectedExecutionException("executor shutdown");
			}
		};
		try {
			RabbitMQConfig rejectingConfig = new RabbitMQConfig(rejecting, 20L, 80L, 40L);
			ReflectionTestUtils.setField(rejectingConfig, "rabbitTemplate", template);
			AtomicInteger exhausted = new AtomicInteger();
			rejectingConfig.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
					productMessage(), exhausted::incrementAndGet);
			assertEquals(1, exhausted.get());
			assertEquals(0, rejectingConfig.pendingAttemptCount());
			assertEquals(1, template.attempts.get());
		} finally {
			rejecting.shutdownNow();
		}
	}

	@Test
	void confirmTimeoutWithDeliveredResultDoesNotCompensate() {
		AtomicInteger exhausted = new AtomicInteger();
		AtomicInteger checks = new AtomicInteger();
		BooleanSupplier delivered = () -> {
			checks.incrementAndGet();
			return true;
		};
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), exhausted::incrementAndGet, delivered);

		// 4 次尝试均无确认 -> 进入结果核验 -> 核验到已送达
		waitUntil(() -> checks.get() >= 1 && config.pendingAttemptCount() == 0 && template.attempts.get() == 4, 5000);
		sleep(200);
		assertEquals(0, exhausted.get());
		assertEquals(0, config.pendingAttemptCount());
		assertEquals(4, template.attempts.get());
		assertEquals(4, template.attemptIds.stream().distinct().count());
	}

	@Test
	void confirmTimeoutUnknownThenNotDeliveredTerminatesAndCompensatesOnce() {
		AtomicInteger exhausted = new AtomicInteger();
		AtomicInteger checks = new AtomicInteger();
		BooleanSupplier delivered = () -> {
			checks.incrementAndGet();
			return false;
		};
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), exhausted::incrementAndGet, delivered);

		waitUntil(() -> exhausted.get() == 1 && config.pendingAttemptCount() == 0, 5000);
		assertEquals(1, exhausted.get());
		assertEquals(0, config.pendingAttemptCount());
		assertEquals(4, template.attempts.get());
		assertTrue(checks.get() >= 2, "unknown outcome should be checked more than once before termination");
		// 终止后的迟到确认不再触发任何补偿
		config.handlePublisherConfirm(new CorrelationData(template.sent.get(0).attemptId()), true, null);
		assertEquals(1, exhausted.get());
	}

	@Test
	void mixedTimeoutThenDisconnectedStillVerifiesDeliveredResult() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		template.failFromAttempt = 1;
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> {
					checks.incrementAndGet();
					return true;
				});

		waitUntil(() -> checks.get() >= 1 && config.pendingAttemptCount() == 0, 4000);
		sleep(150);
		assertEquals(4, template.attempts.get());
		assertTrue(checks.get() >= 1, "timeout must be remembered so later sync failures still verify");
		assertEquals(0, failures.get(), "delivered business result must not trigger failure compensation");
		assertEquals(0, config.pendingAttemptCount());
	}

	@Test
	void verificationTreatsInProgressThenDeliveredWithoutCompensation() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> checks.incrementAndGet() >= 2);

		waitUntil(() -> checks.get() >= 2 && config.pendingAttemptCount() == 0, 5000);
		sleep(150);
		assertEquals(0, failures.get());
		assertEquals(2, checks.get());
		assertEquals(0, config.pendingAttemptCount());
	}

	@Test
	void verificationQueryFailureIsRetriedBoundedlyThenTerminatesWithoutHanging() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> {
					checks.incrementAndGet();
					throw new IllegalStateException("db down");
				});

		waitUntil(() -> failures.get() == 1 && config.pendingAttemptCount() == 0, 6000);
		sleep(150);
		assertEquals(1, failures.get());
		assertEquals(4, checks.get(), "query failures get bounded extra checks before fail-closed termination");
		assertEquals(0, config.pendingAttemptCount());
	}

	@Test
	void verificationQueryFailureThenDeliveredDoesNotCompensate() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> {
					if (checks.incrementAndGet() <= 2) {
						throw new IllegalStateException("db down");
					}
					return true;
				});

		waitUntil(() -> checks.get() >= 3 && config.pendingAttemptCount() == 0, 6000);
		sleep(150);
		assertEquals(0, failures.get());
		assertEquals(3, checks.get());
		assertEquals(0, config.pendingAttemptCount());
	}

	@Test
	void timeoutThenNackStillVerifiesDeliveredResult() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> {
					checks.incrementAndGet();
					return true;
				});

		// 初始发送无确认 -> 确认超时(结果未知) -> 后续重试全部 nack
		waitUntil(() -> template.sent.size() >= 2, 3000);
		config.handlePublisherConfirm(new CorrelationData(template.sent.get(1).attemptId()), false, "nack");
		waitUntil(() -> template.sent.size() >= 3, 3000);
		config.handlePublisherConfirm(new CorrelationData(template.sent.get(2).attemptId()), false, "nack");
		waitUntil(() -> template.sent.size() >= 4, 3000);
		config.handlePublisherConfirm(new CorrelationData(template.sent.get(3).attemptId()), false, "nack");

		waitUntil(() -> checks.get() >= 1 && config.pendingAttemptCount() == 0, 4000);
		sleep(150);
		assertEquals(0, failures.get());
		assertTrue(checks.get() >= 1);
		assertEquals(4, template.attempts.get());
	}

	@Test
	void timeoutThenReturnStillVerifiesDeliveredResult() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> {
					checks.incrementAndGet();
					return true;
				});

		waitUntil(() -> template.sent.size() >= 2, 3000);
		config.handleReturnedMessage(returned(template.sent.get(1).attemptId()));
		waitUntil(() -> template.sent.size() >= 3, 3000);
		config.handleReturnedMessage(returned(template.sent.get(2).attemptId()));
		waitUntil(() -> template.sent.size() >= 4, 3000);
		config.handleReturnedMessage(returned(template.sent.get(3).attemptId()));

		waitUntil(() -> checks.get() >= 1 && config.pendingAttemptCount() == 0, 4000);
		sleep(150);
		assertEquals(0, failures.get());
		assertTrue(checks.get() >= 1);
	}

	@Test
	void timeoutThenRetryScheduleRejectedStillVerifiesDeliveredResult() {
		ScheduledThreadPoolExecutor rejectRetrySchedule = new ScheduledThreadPoolExecutor(2, r -> {
			Thread t = new Thread(r, "mq-test-reject");
			t.setDaemon(true);
			return t;
		}) {
			private int schedules;

			@Override
			public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
				if (++schedules == 2) {
					throw new RejectedExecutionException("retry rejected");
				}
				return super.schedule(command, delay, unit);
			}
		};
		try {
			RabbitMQConfig rejectingConfig = new RabbitMQConfig(rejectRetrySchedule, 20L, 80L, 40L);
			ReflectionTestUtils.setField(rejectingConfig, "rabbitTemplate", template);
			AtomicInteger checks = new AtomicInteger();
			AtomicInteger failures = new AtomicInteger();
			rejectingConfig.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
					productMessage(), failures::incrementAndGet, () -> {
						checks.incrementAndGet();
						return true;
					});

			waitUntil(() -> checks.get() >= 1 && rejectingConfig.pendingAttemptCount() == 0, 4000);
			sleep(150);
			assertEquals(0, failures.get());
			assertTrue(checks.get() >= 1);
			assertEquals(0, rejectingConfig.pendingAttemptCount());
		} finally {
			rejectRetrySchedule.shutdownNow();
		}
	}

	@Test
	void inProgressProbeIsHandedOverToConsumerWithoutCompensationOrHang() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		config.sendSeckillMessageWithProbe("seckill.order.exchange", "seckill.coupon.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> {
					checks.incrementAndGet();
					return RabbitMQConfig.DeliveryState.IN_PROGRESS;
				});

		waitUntil(() -> checks.get() >= 3 && config.pendingAttemptCount() == 0, 6000);
		sleep(150);
		assertEquals(0, failures.get(), "in-progress consumption must not be compensated as not delivered");
		assertEquals(3, checks.get(), "in-progress is observed a bounded number of times then handed over");
		assertEquals(0, config.pendingAttemptCount());
	}

	@Test
	void inProgressThenDeliveredStopsWithoutCompensation() {
		AtomicInteger checks = new AtomicInteger();
		AtomicInteger failures = new AtomicInteger();
		config.sendSeckillMessageWithProbe("seckill.order.exchange", "seckill.coupon.order.routing.key",
				productMessage(), failures::incrementAndGet, () -> checks.incrementAndGet() >= 2
						? RabbitMQConfig.DeliveryState.DELIVERED
						: RabbitMQConfig.DeliveryState.IN_PROGRESS);

		waitUntil(() -> checks.get() >= 2 && config.pendingAttemptCount() == 0, 6000);
		sleep(150);
		assertEquals(0, failures.get());
		assertEquals(2, checks.get());
		assertEquals(0, config.pendingAttemptCount());
	}

	@Test
	void duplicateAndLateConfirmationsAfterAckAreIgnored() {
		AtomicInteger exhausted = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), exhausted::incrementAndGet);
		String attemptId = template.sent.get(0).attemptId();
		config.handlePublisherConfirm(new CorrelationData(attemptId), true, null);
		assertEquals(0, config.pendingAttemptCount());

		config.handlePublisherConfirm(new CorrelationData(attemptId), true, null);
		config.handlePublisherConfirm(new CorrelationData(attemptId), false, "late nack");
		config.handleReturnedMessage(returned(attemptId));
		assertEquals(0, exhausted.get());
		assertEquals(1, template.attempts.get());
	}

	@Test
	void compensationFailureIsRetriedBoundedly() {
		AtomicInteger compensationCalls = new AtomicInteger();
		Runnable onExhausted = () -> {
			if (compensationCalls.incrementAndGet() == 1) {
				throw new IllegalStateException("redis down");
			}
		};
		template.failAll = true;
		assertThrows(AmqpException.class, () -> config.sendSeckillMessage(
				"seckill.order.exchange", "seckill.product.order.routing.key", productMessage(), onExhausted));
		waitUntil(() -> compensationCalls.get() == 2, 3000);
		assertEquals(2, compensationCalls.get());
		assertEquals(0, config.pendingAttemptCount());
	}

	@Test
	void rabbitTemplateBeanCallbacksAreWiredToStateMachine() {
		RabbitTemplate bean = config.rabbitTemplate(null);
		Object confirmCallback = ReflectionTestUtils.getField(bean, "confirmCallback");
		Object returnsCallback = ReflectionTestUtils.getField(bean, "returnsCallback");
		assertNotNull(confirmCallback);
		assertNotNull(returnsCallback);
		// 恢复测试替身用于实际发送，但确认/退回回调仍由上面的 bean 回调触发
		ReflectionTestUtils.setField(config, "rabbitTemplate", template);
		AtomicInteger exhausted = new AtomicInteger();
		config.sendSeckillMessage("seckill.order.exchange", "seckill.product.order.routing.key",
				productMessage(), exhausted::incrementAndGet);
		String attemptId = template.sent.get(0).attemptId();
		((RabbitTemplate.ConfirmCallback) confirmCallback)
				.confirm(new CorrelationData(attemptId), true, null);
		assertEquals(0, config.pendingAttemptCount());
		assertEquals(0, exhausted.get());
	}

	private SeckillProductOrderMessage productMessage() {
		SeckillProductOrderMessage msg = new SeckillProductOrderMessage();
		msg.setMessageId(UUID.randomUUID().toString());
		msg.setUserId(9L);
		msg.setSeckillItemId(7L);
		msg.setActivityId(30L);
		msg.setReservationId("reservation-1");
		return msg;
	}

	private ReturnedMessage returned(String attemptId) {
		MessageProperties properties = new MessageProperties();
		properties.setHeader("x-pending-message-id", attemptId);
		Message message = new Message("{}".getBytes(), properties);
		return new ReturnedMessage(message, 312, "NO_ROUTE", "seckill.order.exchange", "rk");
	}

	private static void waitUntil(BooleanSupplier condition, long timeoutMs) {
		long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
		while (System.nanoTime() < deadline) {
			if (condition.getAsBoolean()) {
				return;
			}
			sleep(10);
		}
		assertTrue(condition.getAsBoolean(), "condition not met within " + timeoutMs + "ms");
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AssertionError(e);
		}
	}

	private static final class FakeTemplate extends RabbitTemplate {
		final AtomicInteger attempts = new AtomicInteger();
		final List<String> attemptIds = Collections.synchronizedList(new ArrayList<>());
		final List<Sent> sent = Collections.synchronizedList(new ArrayList<>());
		volatile boolean failAll;
		volatile int failFromAttempt = Integer.MAX_VALUE;
		volatile int failUntilAttempt = Integer.MAX_VALUE;

		@Override
		public void convertAndSend(String exchange, String routingKey, Object object,
		                           MessagePostProcessor messagePostProcessor, CorrelationData correlationData) {
			int attempt = attempts.getAndIncrement();
			String id = correlationData == null ? null : correlationData.getId();
			attemptIds.add(id);
			boolean shouldFail = failAll || (attempt >= failFromAttempt && attempt < failUntilAttempt);
			if (shouldFail) {
				throw new AmqpException("connection refused");
			}
			sent.add(new Sent(exchange, routingKey, object, id));
		}
	}

	private record Sent(String exchange, String routingKey, Object payload, String attemptId) {
	}
}
