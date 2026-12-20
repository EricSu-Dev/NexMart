package com.nex.nexmart.config;

import com.nex.nexmart.common.constant.RabbitMQConstants;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@Slf4j
@Configuration
public class RabbitMQConfig {

	private RabbitTemplate rabbitTemplate;
	private static final String PENDING_MESSAGE_ID_HEADER = "x-pending-message-id";
	private static final int MAX_PUBLISH_RETRIES = 3;
	private static final int MAX_COMPENSATION_RETRIES = 3;
	private static final int RECOVERY_CHECKS = 2;
	private static final int RECOVERY_CHECK_FAILURE_RETRIES = 2;
	private static final int RECOVERY_IN_PROGRESS_RETRIES = 2;
	private static final long DEFAULT_RETRY_DELAY_BASE_MS = 2000L;
	private static final long DEFAULT_CONFIRM_TIMEOUT_MS = 10000L;
	private static final long DEFAULT_RECOVERY_GRACE_MS = 5000L;

	private final ScheduledExecutorService retryExecutor;
	private final long retryDelayBaseMs;
	private final long confirmTimeoutMs;
	private final long recoveryGraceMs;

	// 待确认消息：按“单次发布尝试”登记，避免旧尝试的迟到回调影响新尝试
	private final ConcurrentHashMap<String, PendingMessage> pendingMap = new ConcurrentHashMap<>();

	/**
	 * 确认结果未知时的业务结果状态：已完成、消费进行中、确定未完成。
	 */
	public enum DeliveryState {
		DELIVERED,
		IN_PROGRESS,
		NOT_DELIVERED
	}

	@FunctionalInterface
	public interface DeliveryProbe {
		DeliveryState probe();
	}

	private static class PendingMessage {
		final String exchange;
		final String routingKey;
		final Object payload;
		final Runnable onExhausted; // 重试耗尽且确定失败后的补偿/通知回调
		final DeliveryProbe deliveryProbe; // 确认结果未知时的业务结果核验
		int retries;
		int attempts;
		String currentAttemptId;
		boolean finished;
		boolean exhaustedCalled;
		boolean recovering;
		// 整个业务请求曾出现过“确认结果未知”的投递尝试，后续任何终止分支都必须先核验业务结果
		boolean uncertainDelivery;
		int checkFailureRetries;
		int inProgressRetries;
		String lastFailure;

		PendingMessage(String exchange, String routingKey, Object payload, Runnable onExhausted,
		               BooleanSupplier deliveredCheck) {
			this(exchange, routingKey, payload, onExhausted,
					deliveredCheck == null ? null : () -> deliveredCheck.getAsBoolean()
							? DeliveryState.DELIVERED : DeliveryState.NOT_DELIVERED);
		}

		PendingMessage(String exchange, String routingKey, Object payload, Runnable onExhausted,
		               DeliveryProbe deliveryProbe) {
			this.exchange = exchange;
			this.routingKey = routingKey;
			this.payload = payload;
			this.onExhausted = onExhausted;
			this.deliveryProbe = deliveryProbe;
		}
	}

	public RabbitMQConfig() {
		this(Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "mq-retry");
			t.setDaemon(true);
			return t;
		}), DEFAULT_RETRY_DELAY_BASE_MS, DEFAULT_CONFIRM_TIMEOUT_MS, DEFAULT_RECOVERY_GRACE_MS);
	}

	RabbitMQConfig(ScheduledExecutorService retryExecutor, long retryDelayBaseMs,
	               long confirmTimeoutMs, long recoveryGraceMs) {
		this.retryExecutor = retryExecutor;
		this.retryDelayBaseMs = retryDelayBaseMs;
		this.confirmTimeoutMs = confirmTimeoutMs;
		this.recoveryGraceMs = recoveryGraceMs;
	}

	// ==================== 死信队列（订单超时取消）====================

	// 延迟交换机（消息先到这里，TTL过期后转发到死信交换机）
	@Bean
	public DirectExchange orderDelayExchange() {
		return new DirectExchange(RabbitMQConstants.ORDER_DELAY_EXCHANGE);
	}

	// 延迟队列（设置TTL + 死信转发目标）
	@Bean
	public Queue orderDelayQueue() {
		return QueueBuilder.durable(RabbitMQConstants.ORDER_DELAY_QUEUE)
				.ttl(15 * 60 * 1000)                        // 15分钟超时
				.deadLetterExchange(RabbitMQConstants.ORDER_DEAD_EXCHANGE)
				.deadLetterRoutingKey(RabbitMQConstants.ORDER_DEAD_ROUTING_KEY)
				.build();
	}

	// 死信交换机（接收过期消息）
	@Bean
	public DirectExchange orderDeadExchange() {
		return new DirectExchange(RabbitMQConstants.ORDER_DEAD_EXCHANGE);
	}

	// 死信队列（消费者监听这里，执行取消订单逻辑）
	@Bean
	public Queue orderDeadQueue() {
		return QueueBuilder.durable(RabbitMQConstants.ORDER_DEAD_QUEUE).build();
	}

	// Binding
	@Bean
	public Binding orderDelayBinding() {
		return BindingBuilder.bind(orderDelayQueue())
				.to(orderDelayExchange())
				.with(RabbitMQConstants.ORDER_DELAY_ROUTING_KEY);
	}

	@Bean
	public Binding orderDeadBinding() {
		return BindingBuilder.bind(orderDeadQueue())
				.to(orderDeadExchange())
				.with(RabbitMQConstants.ORDER_DEAD_ROUTING_KEY);
	}

	@Bean
	public DirectExchange orderTimeoutRetryExchange() {
		return new DirectExchange(RabbitMQConstants.ORDER_TIMEOUT_RETRY_EXCHANGE);
	}

	@Bean
	public Queue orderTimeoutRetryQueue() {
		return QueueBuilder.durable(RabbitMQConstants.ORDER_TIMEOUT_RETRY_QUEUE)
				.ttl(10 * 1000)
				.deadLetterExchange(RabbitMQConstants.ORDER_DEAD_EXCHANGE)
				.deadLetterRoutingKey(RabbitMQConstants.ORDER_DEAD_ROUTING_KEY)
				.build();
	}

	@Bean
	public Binding orderTimeoutRetryBinding() {
		return BindingBuilder.bind(orderTimeoutRetryQueue())
				.to(orderTimeoutRetryExchange())
				.with(RabbitMQConstants.ORDER_TIMEOUT_RETRY_ROUTING_KEY);
	}

	@Bean
	public DirectExchange orderTimeoutFailedExchange() {
		return new DirectExchange(RabbitMQConstants.ORDER_TIMEOUT_FAILED_EXCHANGE);
	}

	@Bean
	public Queue orderTimeoutFailedQueue() {
		return QueueBuilder.durable(RabbitMQConstants.ORDER_TIMEOUT_FAILED_QUEUE).build();
	}

	@Bean
	public Binding orderTimeoutFailedBinding() {
		return BindingBuilder.bind(orderTimeoutFailedQueue())
				.to(orderTimeoutFailedExchange())
				.with(RabbitMQConstants.ORDER_TIMEOUT_FAILED_ROUTING_KEY);
	}

	@Bean
	public DirectExchange seckillOrderExchange() {
		return new DirectExchange(RabbitMQConstants.SECKILL_ORDER_EXCHANGE);
	}

	@Bean
	public DirectExchange seckillRetryExchange() {
		return new DirectExchange(RabbitMQConstants.SECKILL_RETRY_EXCHANGE);
	}

	@Bean
	public DirectExchange seckillFailedExchange() {
		return new DirectExchange(RabbitMQConstants.SECKILL_FAILED_EXCHANGE);
	}

	@Bean
	public Queue seckillProductOrderQueue() {
		return QueueBuilder.durable(RabbitMQConstants.SECKILL_PRODUCT_ORDER_QUEUE).build();
	}

	@Bean
	public Binding seckillProductOrderBinding() {
		return BindingBuilder.bind(seckillProductOrderQueue())
				.to(seckillOrderExchange())
				.with(RabbitMQConstants.SECKILL_PRODUCT_ORDER_ROUTING_KEY);
	}

	@Bean
	public Queue seckillCouponOrderQueue() {
		return QueueBuilder.durable(RabbitMQConstants.SECKILL_COUPON_ORDER_QUEUE).build();
	}

	@Bean
	public Binding seckillCouponOrderBinding() {
		return BindingBuilder.bind(seckillCouponOrderQueue())
				.to(seckillOrderExchange())
				.with(RabbitMQConstants.SECKILL_COUPON_ORDER_ROUTING_KEY);
	}

	@Bean
	public Queue seckillProductOrderRetryQueue() {
		return QueueBuilder.durable(RabbitMQConstants.SECKILL_PRODUCT_ORDER_RETRY_QUEUE)
				.ttl(5 * 1000)
				.deadLetterExchange(RabbitMQConstants.SECKILL_ORDER_EXCHANGE)
				.deadLetterRoutingKey(RabbitMQConstants.SECKILL_PRODUCT_ORDER_ROUTING_KEY)
				.build();
	}

	@Bean
	public Binding seckillProductOrderRetryBinding() {
		return BindingBuilder.bind(seckillProductOrderRetryQueue())
				.to(seckillRetryExchange())
				.with(RabbitMQConstants.SECKILL_PRODUCT_ORDER_RETRY_ROUTING_KEY);
	}

	@Bean
	public Queue seckillCouponOrderRetryQueue() {
		return QueueBuilder.durable(RabbitMQConstants.SECKILL_COUPON_ORDER_RETRY_QUEUE)
				.ttl(5 * 1000)
				.deadLetterExchange(RabbitMQConstants.SECKILL_ORDER_EXCHANGE)
				.deadLetterRoutingKey(RabbitMQConstants.SECKILL_COUPON_ORDER_ROUTING_KEY)
				.build();
	}

	@Bean
	public Binding seckillCouponOrderRetryBinding() {
		return BindingBuilder.bind(seckillCouponOrderRetryQueue())
				.to(seckillRetryExchange())
				.with(RabbitMQConstants.SECKILL_COUPON_ORDER_RETRY_ROUTING_KEY);
	}

	@Bean
	public Queue seckillProductOrderFailedQueue() {
		return QueueBuilder.durable(RabbitMQConstants.SECKILL_PRODUCT_ORDER_FAILED_QUEUE).build();
	}

	@Bean
	public Binding seckillProductOrderFailedBinding() {
		return BindingBuilder.bind(seckillProductOrderFailedQueue())
				.to(seckillFailedExchange())
				.with(RabbitMQConstants.SECKILL_PRODUCT_ORDER_FAILED_ROUTING_KEY);
	}

	@Bean
	public Queue seckillCouponOrderFailedQueue() {
		return QueueBuilder.durable(RabbitMQConstants.SECKILL_COUPON_ORDER_FAILED_QUEUE).build();
	}

	@Bean
	public Binding seckillCouponOrderFailedBinding() {
		return BindingBuilder.bind(seckillCouponOrderFailedQueue())
				.to(seckillFailedExchange())
				.with(RabbitMQConstants.SECKILL_COUPON_ORDER_FAILED_ROUTING_KEY);
	}

	//在应用启动时，自动把代码里声明的队列/交换机/绑定创建到 RabbitMQ 服务器上。
	@Bean
	public RabbitAdmin rabbitAdmin(ConnectionFactory connectionFactory) {
		return new RabbitAdmin(connectionFactory);
	}

	//消息序列化器，把 Java 对象转成 JSON 格式发送，消费者收到后再反序列化回 Java 对象
	@Bean
	public MessageConverter jsonMessageConverter() {
		return new Jackson2JsonMessageConverter();
	}

	/**
	 * 配置 RabbitTemplate，保证生产者到 Broker 的消息不丢失
	 * - Confirm 机制：消息未到达 Broker 时回调 nack，记录日志（生产环境应加重发/补偿）
	 * - Return 机制：消息到达交换机但路由不到队列时回调，记录日志
	 */
	@Bean
	public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory) {
		RabbitTemplate rabbitTemplate = new RabbitTemplate(connectionFactory);
		rabbitTemplate.setMessageConverter(jsonMessageConverter());
		rabbitTemplate.setMandatory(true);

		// 开启 Confirm：失败按有限次数重试（间隔 2s/4s/6s），耗尽后补偿
		rabbitTemplate.setConfirmCallback((correlationData, ack, cause) -> {
			handlePublisherConfirm(correlationData, ack, cause);
		});

		// 开启 Return
		rabbitTemplate.setReturnsCallback(this::handleReturnedMessage);
		this.rabbitTemplate = rabbitTemplate;
		return rabbitTemplate;
	}

	void handlePublisherConfirm(CorrelationData correlationData, boolean ack, String cause) {
		if (correlationData == null || correlationData.getId() == null) {
			return;
		}
		String attemptId = correlationData.getId();
		PendingMessage pm = pendingMap.get(attemptId);
		if (pm == null) {
			// 迟到、重复或非本状态机的确认，直接忽略
			log.debug("[RabbitMQ] 忽略迟到/重复确认 attempt={} ack={}", attemptId, ack);
			return;
		}
		if (ack) {
			if (correlationData.getReturned() != null) {
				onAttemptFailure(pm, attemptId,
						"returned:" + correlationData.getReturned().getReplyCode()
								+ ":" + correlationData.getReturned().getReplyText());
				return;
			}
			if (!pendingMap.remove(attemptId, pm)) {
				return;
			}
			synchronized (pm) {
				if (pm.finished || !attemptId.equals(pm.currentAttemptId)) {
					return;
				}
				pm.finished = true;
				pm.currentAttemptId = null;
			}
			log.debug("[RabbitMQ] 消息已确认 attempt={} exchange={} routingKey={}",
					attemptId, pm.exchange, pm.routingKey);
			return;
		}
		onAttemptFailure(pm, attemptId, cause == null ? "nack" : cause);
	}

	void handleReturnedMessage(ReturnedMessage returned) {
		Object correlationId = returned.getMessage().getMessageProperties()
				.getHeaders().get(PENDING_MESSAGE_ID_HEADER);
		if (correlationId == null) {
			log.error("[RabbitMQ] 消息路由失败且缺少attempt id exchange={} routingKey={} message={}",
					returned.getExchange(), returned.getRoutingKey(), returned.getMessage());
			return;
		}
		String attemptId = correlationId.toString();
		PendingMessage pm = pendingMap.get(attemptId);
		if (pm == null) {
			log.warn("[RabbitMQ] 忽略迟到/重复的路由退回 attempt={} exchange={} routingKey={}",
					attemptId, returned.getExchange(), returned.getRoutingKey());
			return;
		}
		log.error("[RabbitMQ] 消息路由失败 attempt={} exchange={} routingKey={} replyCode={} replyText={}",
				attemptId, returned.getExchange(), returned.getRoutingKey(),
				returned.getReplyCode(), returned.getReplyText());
		onAttemptFailure(pm, attemptId,
				"returned:" + returned.getReplyCode() + ":" + returned.getReplyText());
	}

	private void onAttemptFailure(PendingMessage pm, String attemptId, String reason) {
		if (!pendingMap.remove(attemptId, pm)) {
			return;
		}
		boolean retry = false;
		boolean terminate = false;
		synchronized (pm) {
			if (pm.finished || !attemptId.equals(pm.currentAttemptId)) {
				return;
			}
			pm.currentAttemptId = null;
			pm.lastFailure = reason;
			if (pm.retries < MAX_PUBLISH_RETRIES) {
				pm.retries++;
				retry = true;
			} else {
				terminate = true;
			}
		}
		if (retry) {
			log.warn("[RabbitMQ] 发布失败，第{}次重试 exchange={} routingKey={} reason={}",
					pm.retries, pm.exchange, pm.routingKey, reason);
			scheduleRetry(pm, pm.retries);
		} else if (terminate) {
			log.error("[RabbitMQ] 重试{}次仍失败 exchange={} routingKey={} reason={}",
					MAX_PUBLISH_RETRIES, pm.exchange, pm.routingKey, reason);
			terminate(pm, reason);
		}
	}

	/**
	 * 终止路径统一入口：只要该业务请求曾出现未知投递结果且可核验，就必须先核验业务结果，
	 * 不能因后续同步异常、nack、return 或调度拒绝而直接补偿。
	 */
	private void terminate(PendingMessage pm, String reason) {
		boolean verify = false;
		boolean finishNow = false;
		synchronized (pm) {
			if (pm.finished) {
				return;
			}
			pm.currentAttemptId = null;
			pm.lastFailure = reason;
			if (pm.uncertainDelivery && pm.deliveryProbe != null) {
				if (pm.recovering) {
					return;
				}
				pm.recovering = true;
				verify = true;
			} else {
				pm.finished = true;
				finishNow = true;
			}
		}
		if (verify) {
			log.warn("[RabbitMQ] 请求曾出现未知投递结果，终止前先核验业务结果 exchange={} routingKey={} reason={}",
					pm.exchange, pm.routingKey, reason);
			scheduleRecovery(pm, RECOVERY_CHECKS);
		} else if (finishNow) {
			log.error("[RabbitMQ] 重试耗尽且确定未投递，终止并补偿 exchange={} routingKey={} reason={}",
					pm.exchange, pm.routingKey, reason);
			runExhaustedOnce(pm);
		}
	}

	private void scheduleRetry(PendingMessage pm, int retryNumber) {
		long delay = retryDelayBaseMs * retryNumber;
		try {
			retryExecutor.schedule(() -> executeRetry(pm), delay, TimeUnit.MILLISECONDS);
		} catch (RuntimeException e) {
			log.error("[RabbitMQ] 重试调度被拒 exchange={} routingKey={}", pm.exchange, pm.routingKey, e);
			terminate(pm, "retry-schedule-rejected");
		}
	}

	private void executeRetry(PendingMessage pm) {
		String attemptId;
		synchronized (pm) {
			if (pm.finished) {
				return;
			}
			pm.attempts++;
			attemptId = UUID.randomUUID().toString();
			pm.currentAttemptId = attemptId;
			pendingMap.put(attemptId, pm);
		}
		try {
			sendRaw(pm, attemptId);
		} catch (RuntimeException e) {
			log.error("[RabbitMQ] 第{}次重试同步发送失败 exchange={} routingKey={}",
					pm.attempts - 1, pm.exchange, pm.routingKey, e);
			onAttemptFailure(pm, attemptId, "sync:" + rootMessage(e));
			return;
		}
		scheduleConfirmTimeout(pm, attemptId);
	}

	private void scheduleConfirmTimeout(PendingMessage pm, String attemptId) {
		try {
			retryExecutor.schedule(() -> onConfirmTimeout(pm, attemptId),
					confirmTimeoutMs, TimeUnit.MILLISECONDS);
		} catch (RuntimeException e) {
			log.error("[RabbitMQ] 确认超时监控调度被拒，按结果未知处理 attempt={}", attemptId, e);
			synchronized (pm) {
				if (!pm.finished && attemptId.equals(pm.currentAttemptId)) {
					pm.uncertainDelivery = true;
				}
			}
			onAttemptFailure(pm, attemptId, "confirm-timeout-schedule-rejected");
		}
	}

	private void onConfirmTimeout(PendingMessage pm, String attemptId) {
		if (!pendingMap.remove(attemptId, pm)) {
			return;
		}
		boolean retry = false;
		boolean recover = false;
		synchronized (pm) {
			if (pm.finished || !attemptId.equals(pm.currentAttemptId)) {
				return;
			}
			pm.currentAttemptId = null;
			pm.lastFailure = "confirm-timeout";
			// 保留“该请求曾出现未知投递结果”的事实，后续任何终止分支都不能绕开核验
			pm.uncertainDelivery = true;
			if (pm.retries < MAX_PUBLISH_RETRIES) {
				pm.retries++;
				retry = true;
			} else {
				pm.recovering = true;
				recover = true;
			}
		}
		if (retry) {
			log.warn("[RabbitMQ] 确认结果未知（超时），第{}次重试发布同一消息 exchange={} routingKey={}",
					pm.retries, pm.exchange, pm.routingKey);
			scheduleRetry(pm, pm.retries);
		} else if (recover) {
			log.warn("[RabbitMQ] 确认结果未知且重试耗尽，开始核验业务结果 exchange={} routingKey={}",
					pm.exchange, pm.routingKey);
			scheduleRecovery(pm, RECOVERY_CHECKS);
		}
	}

	private void scheduleRecovery(PendingMessage pm, int remainingChecks) {
		try {
			retryExecutor.schedule(() -> runRecoveryCheck(pm, remainingChecks),
					recoveryGraceMs, TimeUnit.MILLISECONDS);
		} catch (RuntimeException e) {
			log.error("[RabbitMQ] 结果核验调度被拒，按未投递终止并补偿 exchange={} routingKey={}",
					pm.exchange, pm.routingKey, e);
			finishFailure(pm, "recovery-schedule-rejected");
		}
	}

	private void runRecoveryCheck(PendingMessage pm, int remainingChecks) {
		synchronized (pm) {
			if (pm.finished) {
				return;
			}
		}
		DeliveryState state = DeliveryState.NOT_DELIVERED;
		boolean checkFailed = false;
		if (pm.deliveryProbe != null) {
			try {
				DeliveryState probed = pm.deliveryProbe.probe();
				state = probed == null ? DeliveryState.NOT_DELIVERED : probed;
			} catch (RuntimeException e) {
				checkFailed = true;
				log.warn("[RabbitMQ] 核验业务结果查询失败 exchange={} routingKey={}",
						pm.exchange, pm.routingKey, e);
			}
		}
		if (state == DeliveryState.DELIVERED) {
			synchronized (pm) {
				if (pm.finished) {
					return;
				}
				pm.finished = true;
				pm.recovering = false;
				pm.currentAttemptId = null;
			}
			log.info("[RabbitMQ] 确认超时后核验到业务结果已完成，不再补偿 exchange={} routingKey={}",
					pm.exchange, pm.routingKey);
			return;
		}
		if (!checkFailed && state == DeliveryState.IN_PROGRESS) {
			// 消费进行中：消息已交付消费者，由其终态收敛；有限观察后不再由发布端补偿，避免误补已成功的券
			boolean handover = false;
			synchronized (pm) {
				if (pm.finished) {
					return;
				}
				if (pm.inProgressRetries < RECOVERY_IN_PROGRESS_RETRIES) {
					pm.inProgressRetries++;
				} else {
					pm.finished = true;
					pm.recovering = false;
					pm.currentAttemptId = null;
					handover = true;
				}
			}
			if (handover) {
				log.info("[RabbitMQ] 业务仍在消费处理中，交由消费端终态收敛，发布端不再补偿 exchange={} routingKey={}",
						pm.exchange, pm.routingKey);
				return;
			}
			log.warn("[RabbitMQ] 业务仍在消费处理中，{}ms 后再次核验({}/{}) exchange={} routingKey={}",
					recoveryGraceMs, pm.inProgressRetries, RECOVERY_IN_PROGRESS_RETRIES,
					pm.exchange, pm.routingKey);
			scheduleRecovery(pm, remainingChecks);
			return;
		}
		if (checkFailed) {
			// 查询失败既不能当作已完成，也不能直接当作未投递；单独给有限次额外核验，仍失败则失败关闭释放占用
			boolean retryCheck = false;
			synchronized (pm) {
				if (!pm.finished && pm.checkFailureRetries < RECOVERY_CHECK_FAILURE_RETRIES) {
					pm.checkFailureRetries++;
					retryCheck = true;
				}
			}
			if (retryCheck) {
				log.warn("[RabbitMQ] 核验查询失败，{}ms 后重试核验({}/{}) exchange={} routingKey={}",
						recoveryGraceMs, pm.checkFailureRetries, RECOVERY_CHECK_FAILURE_RETRIES,
						pm.exchange, pm.routingKey);
				scheduleRecovery(pm, remainingChecks);
				return;
			}
		}
		if (remainingChecks > 1) {
			log.warn("[RabbitMQ] 暂未核验到业务结果，{}ms 后再次核验 exchange={} routingKey={}",
					recoveryGraceMs, pm.exchange, pm.routingKey);
			scheduleRecovery(pm, remainingChecks - 1);
			return;
		}
		if (checkFailed) {
			log.error("[RabbitMQ] 确认结果未知且核验查询持续失败，失败关闭并补偿 exchange={} routingKey={}",
					pm.exchange, pm.routingKey);
			finishFailure(pm, "verification-query-failed");
			return;
		}
		log.error("[RabbitMQ] 确认结果未知且重试耗尽，核验仍未完成，按未投递终止并补偿 exchange={} routingKey={}",
				pm.exchange, pm.routingKey);
		finishFailure(pm, "unknown-not-delivered");
	}

	private void finishFailure(PendingMessage pm, String reason) {
		boolean finish = false;
		synchronized (pm) {
			if (!pm.finished) {
				pm.finished = true;
				pm.recovering = false;
				pm.currentAttemptId = null;
				pm.lastFailure = reason;
				finish = true;
			}
		}
		if (finish) {
			runExhaustedOnce(pm);
		}
	}

	private void runExhaustedOnce(PendingMessage pm) {
		synchronized (pm) {
			if (pm.exhaustedCalled) {
				return;
			}
			pm.exhaustedCalled = true;
		}
		if (pm.onExhausted == null) {
			return;
		}
		try {
			pm.onExhausted.run();
		} catch (RuntimeException e) {
			log.error("[RabbitMQ] 终止补偿执行失败，将有限重试补偿 exchange={} routingKey={}",
					pm.exchange, pm.routingKey, e);
			scheduleCompensationRetry(pm, 1);
		}
	}

	private void scheduleCompensationRetry(PendingMessage pm, int attempt) {
		if (attempt > MAX_COMPENSATION_RETRIES) {
			log.error("[RabbitMQ] 终止补偿重试耗尽 exchange={} routingKey={}", pm.exchange, pm.routingKey);
			return;
		}
		try {
			retryExecutor.schedule(() -> {
				try {
					pm.onExhausted.run();
				} catch (RuntimeException e) {
					log.error("[RabbitMQ] 第{}次终止补偿重试失败 exchange={} routingKey={}",
							attempt, pm.exchange, pm.routingKey, e);
					scheduleCompensationRetry(pm, attempt + 1);
				}
			}, retryDelayBaseMs * attempt, TimeUnit.MILLISECONDS);
		} catch (RuntimeException e) {
			log.error("[RabbitMQ] 终止补偿重试调度被拒 exchange={} routingKey={}", pm.exchange, pm.routingKey, e);
		}
	}

	private void sendRaw(PendingMessage pm, String attemptId) {
		rabbitTemplate.convertAndSend(
				pm.exchange,
				pm.routingKey,
				pm.payload,
				message -> {
					message.getMessageProperties().setHeader(PENDING_MESSAGE_ID_HEADER, attemptId);
					return message;
				},
				new CorrelationData(attemptId));
	}

	private void publishInitial(PendingMessage pm, boolean compensateOnSyncFailure) {
		String attemptId;
		synchronized (pm) {
			pm.attempts = 1;
			attemptId = UUID.randomUUID().toString();
			pm.currentAttemptId = attemptId;
			pendingMap.put(attemptId, pm);
		}
		try {
			sendRaw(pm, attemptId);
		} catch (RuntimeException e) {
			boolean failed = pendingMap.remove(attemptId, pm);
			boolean compensate = false;
			synchronized (pm) {
				if (failed && attemptId.equals(pm.currentAttemptId) && !pm.finished) {
					pm.currentAttemptId = null;
					pm.finished = true;
					pm.lastFailure = "sync:" + rootMessage(e);
					compensate = compensateOnSyncFailure;
				}
			}
			if (compensate) {
				runExhaustedOnce(pm);
			}
			throw e;
		}
		scheduleConfirmTimeout(pm, attemptId);
	}

	private String rootMessage(Throwable cause) {
		String message = cause.getMessage();
		if (message == null || message.isBlank()) {
			return cause.getClass().getSimpleName();
		}
		return message.length() > 200 ? message.substring(0, 200) : message;
	}

	int pendingAttemptCount() {
		return pendingMap.size();
	}

	/**
	 * 发送订单超时取消延迟消息（带 Confirm 重试，有定时兜底无 rollback）
	 */
	public void sendOrderTimeoutMessage(Long orderId) {
		Map<String, Object> msg = new HashMap<>();
		msg.put("orderId", orderId);
		PendingMessage pm = new PendingMessage(
				RabbitMQConstants.ORDER_DELAY_EXCHANGE,
				RabbitMQConstants.ORDER_DELAY_ROUTING_KEY,
				msg, null, (BooleanSupplier) null);
		publishInitial(pm, false);
	}

	/**
	 * 发送秒杀异步下单消息（带 Confirm 重试，重试耗尽后触发 onExhausted 回滚 Redis）
	 */
	public void sendSeckillMessage(String exchange, String routingKey,
	                               Object payload, Runnable onExhausted) {
		sendSeckillMessage(exchange, routingKey, payload, onExhausted, null);
	}

	/**
	 * 发送秒杀异步下单消息，支持确认结果未知时核验业务结果，避免把已送达的消息误判为未投递。
	 */
	public void sendSeckillMessage(String exchange, String routingKey,
	                               Object payload, Runnable onExhausted, BooleanSupplier deliveredCheck) {
		PendingMessage pm = new PendingMessage(exchange, routingKey, payload, onExhausted, deliveredCheck);
		publishInitial(pm, true);
	}

	/**
	 * 发送秒杀异步下单消息，确认结果未知时区分已完成/消费进行中/确定未完成，避免误补已成功的券。
	 */
	public void sendSeckillMessageWithProbe(String exchange, String routingKey,
	                                        Object payload, Runnable onExhausted, DeliveryProbe deliveryProbe) {
		PendingMessage pm = new PendingMessage(exchange, routingKey, payload, onExhausted, deliveryProbe);
		publishInitial(pm, true);
	}
}
