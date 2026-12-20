package com.nex.nexmart.rabbit.mq.consumer;

import com.alibaba.fastjson.JSON;
import com.nex.nexmart.common.constant.RabbitMQConstants;
import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage;
import com.nex.nexmart.rabbit.mq.message.SeckillProductOrderMessage;
import com.nex.nexmart.service.impl.order.OrderServiceImpl;
import com.nex.nexmart.service.impl.seckill.SeckillOrderServiceImpl;
import com.nex.nexmart.websocket.CsWebSocketSessionManager;
import com.rabbitmq.client.Channel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class OrderMQConsumer {

	private static final int MAX_CONSUME_RETRY = 3;
	private static final String FAILURE_REASON_HEADER = "x-failure-reason";
	private static final long COUPON_PROCESS_LEASE_SECONDS = 60L;
	private static final DefaultRedisScript<Long> RELEASE_PROCESSING_LEASE =
			new DefaultRedisScript<>(RedisSeckillConstants.RELEASE_LOCK_SCRIPT, Long.class);

	private final OrderServiceImpl orderService;
	private final RedisTemplate<String, String> redisTemplate;
	private final CsWebSocketSessionManager sessionManager;
	private final SeckillOrderServiceImpl seckillOrderService;
	private final RabbitTemplate rabbitTemplate;

	// 以下两项供测试调整等待时间，不参与构造注入
	private long forwardConfirmTimeoutMs = 5000L;
	private long requeueDelayMs = 1000L;

	@RabbitListener(queues = RabbitMQConstants.ORDER_DEAD_QUEUE)
	public void handleOrderTimeout(Map<String, Object> msg, Channel channel,
	                               @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag,
	                               @Header(name = RabbitMQConstants.MQ_RETRY_COUNT_HEADER, required = false) Integer retryCount)
			throws IOException {
		Long orderId = null;
		try {
			orderId = Long.valueOf(msg.get("orderId").toString());
			log.info("[OrderTimeout] received timeout message orderId={} retryCount={}", orderId, retryCountOrZero(retryCount));
			orderService.cancelOrderByTimeout(orderId);
		} catch (Exception e) {
			log.error("[OrderTimeout] consume failed orderId={} retryCount={}", orderId, retryCountOrZero(retryCount), e);
			boolean forwarded = false;
			try {
				forwarded = handleOrderTimeoutFailure(msg, retryCount, e);
			} catch (Exception retryException) {
				log.error("[OrderTimeout] retry dispatch failed orderId={}", orderId, retryException);
			}
			if (forwarded) {
				channel.basicAck(deliveryTag, false);
			} else {
				requeueAfterDelay(channel, deliveryTag, "OrderTimeout");
			}
			return;
		}
		channel.basicAck(deliveryTag, false);
	}

	@RabbitListener(queues = RabbitMQConstants.SECKILL_COUPON_ORDER_QUEUE)
	public void handleSeckillCouponOrder(SeckillCouponMessage message, Channel channel,
	                                     @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag,
	                                     @Header(name = RabbitMQConstants.MQ_RETRY_COUNT_HEADER, required = false) Integer retryCount)
			throws IOException {
		Long userId = message.getUserId();
		Long seckillItemId = message.getSeckillItemId();
		String messageId = message.getMessageId();
		log.info("[SeckillMQ] received coupon order userId={} seckillItemId={} messageId={} retryCount={}",
				userId, seckillItemId, messageId, retryCountOrZero(retryCount));

		String doneKey = RedisSeckillConstants.SECKILL_MSG_DONE + messageId;
		String abortedKey = RedisSeckillConstants.SECKILL_MSG_ABORTED + messageId;
		String compensatedKey = RedisSeckillConstants.SECKILL_MSG_COMPENSATED + messageId;
		String processingKey = RedisSeckillConstants.SECKILL_MSG_PROCESSING + messageId;
		String failedForwardedKey = RedisSeckillConstants.SECKILL_MSG_FAILED_FORWARDED + messageId;

		// 1. 成功终态：已发券直接跳过
		boolean done;
		try {
			done = Boolean.TRUE.equals(redisTemplate.hasKey(doneKey));
		} catch (Exception redisError) {
			log.error("[SeckillMQ] coupon done check failed, requeue userId={} messageId={}",
					userId, messageId, redisError);
			requeueAfterDelay(channel, deliveryTag, "SeckillCouponDoneCheck");
			return;
		}
		if (done) {
			log.warn("[SeckillMQ] coupon already done, skip userId={} messageId={}", userId, messageId);
			channel.basicAck(deliveryTag, false);
			return;
		}

		// 2. 补偿/终止终态：绝不再发券，只补未完成的失败转发与通知
		boolean terminal;
		try {
			terminal = Boolean.TRUE.equals(redisTemplate.hasKey(abortedKey))
					|| Boolean.TRUE.equals(redisTemplate.hasKey(compensatedKey));
		} catch (Exception redisError) {
			log.error("[SeckillMQ] coupon terminal check failed, requeue userId={} messageId={}",
					userId, messageId, redisError);
			requeueAfterDelay(channel, deliveryTag, "SeckillCouponTerminalCheck");
			return;
		}
		if (terminal) {
			completeCouponTerminal(message, channel, deliveryTag, retryCount, failedForwardedKey);
			return;
		}

		// 3. 处理中租约：同一时刻只允许一个消费者处理，进程中断后租约过期可恢复
		String leaseOwner = UUID.randomUUID().toString();
		boolean acquired;
		try {
			acquired = Boolean.TRUE.equals(redisTemplate.opsForValue()
					.setIfAbsent(processingKey, leaseOwner, COUPON_PROCESS_LEASE_SECONDS, TimeUnit.SECONDS));
		} catch (Exception redisError) {
			log.error("[SeckillMQ] coupon lease acquire failed, requeue userId={} messageId={}",
					userId, messageId, redisError);
			requeueAfterDelay(channel, deliveryTag, "SeckillCouponLease");
			return;
		}
		if (!acquired) {
			log.warn("[SeckillMQ] coupon message is being processed, requeue userId={} messageId={}",
					userId, messageId);
			requeueAfterDelay(channel, deliveryTag, "SeckillCouponProcessing");
			return;
		}

		Exception failure = null;
		try {
			seckillOrderService.createCouponOrderAsync(userId, seckillItemId, messageId);
		} catch (Exception e) {
			failure = e;
		}
		if (failure != null) {
			log.error("[SeckillMQ] coupon order failed userId={} seckillItemId={} messageId={}",
					userId, seckillItemId, messageId, failure);
			releaseProcessingLease(processingKey, leaseOwner);
			// 并发消费者已提交同一消息：数据库唯一索引兜底，按成功处理，不补偿、不发失败通知
			if (isDuplicateIssued(failure, messageId)) {
				log.warn("[SeckillMQ] coupon already issued by another consumer userId={} messageId={}",
						userId, messageId);
				markCouponDoneQuietly(doneKey, messageId);
				channel.basicAck(deliveryTag, false);
				return;
			}
			int currentRetry = retryCountOrZero(retryCount);
			boolean deterministic = failure instanceof BusinessException;
			if (!deterministic && currentRetry < MAX_CONSUME_RETRY) {
				int nextRetry = currentRetry + 1;
				boolean forwarded = publishWithRetryHeader(
						RabbitMQConstants.SECKILL_RETRY_EXCHANGE,
						RabbitMQConstants.SECKILL_COUPON_ORDER_RETRY_ROUTING_KEY,
						message, nextRetry, failure);
				if (forwarded) {
					log.warn("[SeckillMQ] coupon sent to retry queue userId={} seckillItemId={} retryCount={}",
							userId, seckillItemId, nextRetry);
					channel.basicAck(deliveryTag, false);
				} else {
					requeueAfterDelay(channel, deliveryTag, "SeckillCouponRetry");
				}
				return;
			}

			boolean shouldNotify;
			try {
				shouldNotify = seckillOrderService.compensateCouponClaim(message);
			} catch (Exception compensateError) {
				log.error("[SeckillMQ] coupon compensation failed, requeue userId={} messageId={}",
						userId, messageId, compensateError);
				requeueAfterDelay(channel, deliveryTag, "SeckillCouponCompensate");
				return;
			}
			if (!shouldNotify) {
				log.warn("[SeckillMQ] coupon already issued, skip failure compensation userId={} messageId={}",
						userId, messageId);
				markCouponDoneQuietly(doneKey, messageId);
				channel.basicAck(deliveryTag, false);
				return;
			}
			// 补偿成功即进入终态：先持久化终止标记再转发失败队列，转发失败时标记保留，重投只补未完成部分
			try {
				seckillOrderService.markCouponAborted(message);
			} catch (Exception abortError) {
				log.error("[SeckillMQ] mark coupon aborted failed, compensated marker remains terminal userId={} messageId={}",
						userId, messageId, abortError);
			}
			markKeyQuietly(abortedKey);
			boolean forwarded = publishWithRetryHeader(
					RabbitMQConstants.SECKILL_FAILED_EXCHANGE,
					RabbitMQConstants.SECKILL_COUPON_ORDER_FAILED_ROUTING_KEY,
					message, currentRetry, failure);
			if (!forwarded) {
				requeueAfterDelay(channel, deliveryTag, "SeckillCouponFailed");
				return;
			}
			markKeyQuietly(failedForwardedKey);
			notifyCouponFailureOnce(message);
			channel.basicAck(deliveryTag, false);
			log.error("[SeckillMQ] coupon failed and sent to failed queue userId={} seckillItemId={} retryCount={}",
					userId, seckillItemId, currentRetry);
			return;
		}

		releaseProcessingLease(processingKey, leaseOwner);
		markCouponDoneAndNotifySuccess(message, doneKey);
		channel.basicAck(deliveryTag, false);
	}

	@RabbitListener(queues = RabbitMQConstants.SECKILL_PRODUCT_ORDER_QUEUE)
	public void handleSeckillProductOrder(SeckillProductOrderMessage message, Channel channel,
	                                      @Header(AmqpHeaders.DELIVERY_TAG) long deliveryTag,
	                                      @Header(name = RabbitMQConstants.MQ_RETRY_COUNT_HEADER, required = false) Integer retryCount)
			throws IOException {
		Long userId = message.getUserId();
		Long seckillItemId = message.getSeckillItemId();
		log.info("[SeckillMQ] received product order userId={} seckillItemId={} messageId={} retryCount={}",
				userId, seckillItemId, message.getMessageId(), retryCountOrZero(retryCount));

		try {
			seckillOrderService.createProductOrderAsync(message);
		} catch (Exception e) {
			log.error("[SeckillMQ] product order failed userId={} seckillItemId={} messageId={}",
					userId, seckillItemId, message.getMessageId(), e);
			int currentRetry = retryCountOrZero(retryCount);
			if (currentRetry < MAX_CONSUME_RETRY) {
				int nextRetry = currentRetry + 1;
				boolean forwarded = publishWithRetryHeader(
						RabbitMQConstants.SECKILL_RETRY_EXCHANGE,
						RabbitMQConstants.SECKILL_PRODUCT_ORDER_RETRY_ROUTING_KEY,
						message, nextRetry, e);
				if (forwarded) {
					log.warn("[SeckillMQ] product sent to retry queue userId={} seckillItemId={} retryCount={}",
							userId, seckillItemId, nextRetry);
					channel.basicAck(deliveryTag, false);
				} else {
					requeueAfterDelay(channel, deliveryTag, "SeckillProductRetry");
				}
				return;
			}

			try {
				seckillOrderService.releaseProductClaim(message);
			} catch (Exception rollbackException) {
				log.error("[SeckillMQ] product claim release failed, requeue userId={} messageId={}",
						userId, message.getMessageId(), rollbackException);
				requeueAfterDelay(channel, deliveryTag, "SeckillProductCompensate");
				return;
			}
			boolean forwarded = publishWithRetryHeader(
					RabbitMQConstants.SECKILL_FAILED_EXCHANGE,
					RabbitMQConstants.SECKILL_PRODUCT_ORDER_FAILED_ROUTING_KEY,
					message, currentRetry, e);
			if (!forwarded) {
				requeueAfterDelay(channel, deliveryTag, "SeckillProductFailed");
				return;
			}
			sendSeckillResult(userId, false, "抢购失败，请重试");
			channel.basicAck(deliveryTag, false);
			log.error("[SeckillMQ] product retry exhausted, sent to failed queue userId={} seckillItemId={}",
					userId, seckillItemId);
			return;
		}

		try {
			sendSeckillResult(userId, true, "抢购成功");
		} catch (Exception notifyError) {
			log.warn("[SeckillMQ] product success notification failed userId={} messageId={}",
					userId, message.getMessageId(), notifyError);
		}
		channel.basicAck(deliveryTag, false);
	}

	private boolean handleOrderTimeoutFailure(Map<String, Object> msg, Integer retryCount, Exception cause) {
		int currentRetry = retryCountOrZero(retryCount);
		if (currentRetry < MAX_CONSUME_RETRY) {
			int nextRetry = currentRetry + 1;
			boolean forwarded = publishWithRetryHeader(
					RabbitMQConstants.ORDER_TIMEOUT_RETRY_EXCHANGE,
					RabbitMQConstants.ORDER_TIMEOUT_RETRY_ROUTING_KEY,
					msg,
					nextRetry,
					cause);
			if (forwarded) {
				log.warn("[OrderTimeout] sent to retry queue retryCount={} msg={}", nextRetry, msg);
			}
			return forwarded;
		}

		boolean forwarded = publishWithRetryHeader(
				RabbitMQConstants.ORDER_TIMEOUT_FAILED_EXCHANGE,
				RabbitMQConstants.ORDER_TIMEOUT_FAILED_ROUTING_KEY,
				msg,
				currentRetry,
				cause);
		if (forwarded) {
			log.error("[OrderTimeout] retry exhausted, sent to failed queue msg={}", msg);
		}
		return forwarded;
	}

	/**
	 * 发布转发消息并等待 Broker 确认且未退回，返回 true 才允许 ACK 原消息。
	 */
	private boolean publishWithRetryHeader(String exchange, String routingKey, Object payload, int retryCount, Exception cause) {
		CorrelationData correlationData = new CorrelationData(UUID.randomUUID().toString());
		try {
			rabbitTemplate.convertAndSend(exchange, routingKey, payload, message -> {
				message.getMessageProperties().setHeader(RabbitMQConstants.MQ_RETRY_COUNT_HEADER, retryCount);
				message.getMessageProperties().setHeader(FAILURE_REASON_HEADER, rootMessage(cause));
				return message;
			}, correlationData);
			CorrelationData.Confirm confirm = correlationData.getFuture()
					.get(forwardConfirmTimeoutMs, TimeUnit.MILLISECONDS);
			if (confirm == null || !confirm.isAck()) {
				log.error("[MQ] 转发消息未获Broker确认 exchange={} routingKey={} retryCount={} reason={}",
						exchange, routingKey, retryCount, confirm == null ? "no-confirm" : confirm.getReason());
				return false;
			}
			if (correlationData.getReturned() != null) {
				log.error("[MQ] 转发消息不可路由 exchange={} routingKey={} retryCount={} replyCode={} replyText={}",
						exchange, routingKey, retryCount,
						correlationData.getReturned().getReplyCode(),
						correlationData.getReturned().getReplyText());
				return false;
			}
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			log.error("[MQ] 等待转发确认被中断 exchange={} routingKey={} retryCount={}",
					exchange, routingKey, retryCount, e);
			return false;
		} catch (Exception e) {
			log.error("[MQ] 转发消息异常或确认超时 exchange={} routingKey={} retryCount={}",
					exchange, routingKey, retryCount, e);
			return false;
		}
	}

	private void requeueAfterDelay(Channel channel, long deliveryTag, String scene) throws IOException {
		if (requeueDelayMs > 0) {
			try {
				Thread.sleep(requeueDelayMs);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		log.warn("[MQ] {} 转发未确认，保留原消息并延迟重新入队 deliveryTag={}", scene, deliveryTag);
		channel.basicNack(deliveryTag, false, true);
	}

	private void completeCouponTerminal(SeckillCouponMessage message, Channel channel, long deliveryTag,
	                                    Integer retryCount, String failedForwardedKey) throws IOException {
		boolean forwardedAlready;
		try {
			forwardedAlready = Boolean.TRUE.equals(redisTemplate.hasKey(failedForwardedKey));
		} catch (Exception redisError) {
			log.error("[SeckillMQ] coupon failed-forward state check failed, requeue userId={} messageId={}",
					message.getUserId(), message.getMessageId(), redisError);
			requeueAfterDelay(channel, deliveryTag, "SeckillCouponTerminalState");
			return;
		}
		if (forwardedAlready) {
			log.warn("[SeckillMQ] coupon terminal failure already forwarded, skip userId={} messageId={}",
					message.getUserId(), message.getMessageId());
			channel.basicAck(deliveryTag, false);
			return;
		}
		// 补偿终态只补失败转发与通知，绝不再次调用发券业务
		boolean forwarded = publishWithRetryHeader(
				RabbitMQConstants.SECKILL_FAILED_EXCHANGE,
				RabbitMQConstants.SECKILL_COUPON_ORDER_FAILED_ROUTING_KEY,
				message, retryCountOrZero(retryCount), new BusinessException("抢券请求已终止"));
		if (!forwarded) {
			requeueAfterDelay(channel, deliveryTag, "SeckillCouponTerminalFailed");
			return;
		}
		markKeyQuietly(failedForwardedKey);
		notifyCouponFailureOnce(message);
		channel.basicAck(deliveryTag, false);
	}

	private void notifyCouponFailureOnce(SeckillCouponMessage message) {
		try {
			if (seckillOrderService.claimCouponFailureNotification(message)) {
				sendSeckillResult(message.getUserId(), false, "抢券失败，请重试");
			}
		} catch (Exception notifyError) {
			log.warn("[SeckillMQ] coupon failure notification guard failed userId={} messageId={}",
					message.getUserId(), message.getMessageId(), notifyError);
			sendSeckillResult(message.getUserId(), false, "抢券失败，请重试");
		}
	}

	private void markCouponDoneAndNotifySuccess(SeckillCouponMessage message, String doneKey) {
		boolean notify = true;
		try {
			notify = Boolean.TRUE.equals(redisTemplate.opsForValue()
					.setIfAbsent(doneKey, "1", 1, TimeUnit.DAYS));
		} catch (Exception doneError) {
			log.warn("[SeckillMQ] mark coupon done failed userId={} messageId={}",
					message.getUserId(), message.getMessageId(), doneError);
		}
		// 旧版去重键仅作为兼容标记写入，不再作为处理中/成功判定依据
		markKeyQuietly(RedisSeckillConstants.SECKILL_MSG_DEDUP + message.getMessageId());
		if (!notify) {
			return;
		}
		try {
			sendSeckillResult(message.getUserId(), true, "抢券成功");
		} catch (Exception notifyError) {
			log.warn("[SeckillMQ] coupon success notification failed userId={} messageId={}",
					message.getUserId(), message.getMessageId(), notifyError);
		}
	}

	private void markCouponDoneQuietly(String doneKey, String messageId) {
		try {
			redisTemplate.opsForValue().setIfAbsent(doneKey, "1", 1, TimeUnit.DAYS);
		} catch (Exception doneError) {
			log.warn("[SeckillMQ] mark coupon done failed messageId={}", messageId, doneError);
		}
		markKeyQuietly(RedisSeckillConstants.SECKILL_MSG_DEDUP + messageId);
	}

	private void markKeyQuietly(String key) {
		try {
			redisTemplate.opsForValue().set(key, "1", 1, TimeUnit.DAYS);
		} catch (Exception e) {
			log.warn("[SeckillMQ] mark redis key failed key={}", key, e);
		}
	}

	private void releaseProcessingLease(String processingKey, String owner) {
		try {
			redisTemplate.execute(RELEASE_PROCESSING_LEASE, List.of(processingKey), owner);
		} catch (Exception e) {
			log.warn("[SeckillMQ] release coupon processing lease failed key={}", processingKey, e);
		}
	}

	private boolean isDuplicateIssued(Exception failure, String messageId) {
		if (!(failure instanceof org.springframework.dao.DataIntegrityViolationException)
				&& !hasCause(failure, org.springframework.dao.DataIntegrityViolationException.class)) {
			return false;
		}
		try {
			return seckillOrderService.couponIssuedForMessage(messageId);
		} catch (Exception queryError) {
			log.warn("[SeckillMQ] check issued coupon after duplicate failed messageId={}", messageId, queryError);
			return false;
		}
	}

	private boolean hasCause(Throwable error, Class<? extends Throwable> type) {
		Throwable current = error;
		while (current != null) {
			if (type.isInstance(current)) {
				return true;
			}
			current = current.getCause();
		}
		return false;
	}

	private void sendSeckillResult(Long userId, boolean success, String message) {
		sessionManager.sendToUser(userId, JSON.toJSONString(Map.of(
				"type", "SECKILL_RESULT",
				"success", success,
				"message", message
		)));
	}

	private int retryCountOrZero(Integer retryCount) {
		return retryCount == null ? 0 : retryCount;
	}

	private String rootMessage(Exception cause) {
		String message = cause.getMessage();
		if (message == null || message.isBlank()) {
			return cause.getClass().getSimpleName();
		}
		return message.length() > 200 ? message.substring(0, 200) : message;
	}

	void setForwardConfirmTimeoutMs(long forwardConfirmTimeoutMs) {
		this.forwardConfirmTimeoutMs = forwardConfirmTimeoutMs;
	}

	void setRequeueDelayMs(long requeueDelayMs) {
		this.requeueDelayMs = requeueDelayMs;
	}
}
