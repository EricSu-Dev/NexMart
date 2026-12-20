package com.nex.nexmart.service.impl.seckill;

import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.CouponMapper;
import com.nex.nexmart.support.SeckillCouponFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class SeckillCouponReceiveWindowTest {

	private SeckillCouponFixture fx;

	@BeforeEach
	void setUp() {
		fx = new SeckillCouponFixture();
	}

	@AfterEach
	void tearDown() {
		fx.close();
	}

	@Test
	void entryRejectsBeforeStartAndAfterEndWithoutRedisOrMessage() {
		LocalDateTime now = SeckillCouponFixture.BASE_TIME;
		fx.setCouponWindow(now.plusMinutes(1), now.plusHours(1));
		assertBusiness(() -> fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID),
				"尚未开始");
		assertNull(fx.redisStock());
		assertEquals(0, fx.rabbit.sends.size());

		fx.setCouponWindow(now.minusHours(1), now.minusSeconds(1));
		assertBusiness(() -> fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID),
				"已截止");
		assertNull(fx.redisStock());
		assertEquals(0, fx.rabbit.sends.size());
		assertEquals(0, fx.couponUserCount());
	}

	@Test
	void entryAcceptsAtStartExactlyAtEndBeforeEndAndNullBounds() {
		LocalDateTime now = SeckillCouponFixture.BASE_TIME;

		fx.setCouponWindow(now, now.plusHours(1));
		fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID);
		assertEquals("4", fx.redisStock());
		assertEquals("1", fx.redisUserCount(SeckillCouponFixture.USER_ID));

		fx.setCouponWindow(now.minusHours(1), now);
		fx.transactionalService.createCouponOrder(10L, SeckillCouponFixture.ITEM_ID);
		assertEquals("3", fx.redisStock());
		assertEquals("1", fx.redisUserCount(10L));

		fx.setCouponWindow(now.minusHours(1), now.plusSeconds(1));
		fx.transactionalService.createCouponOrder(11L, SeckillCouponFixture.ITEM_ID);
		assertEquals("2", fx.redisStock());

		fx.setCouponWindow(null, null);
		fx.transactionalService.createCouponOrder(12L, SeckillCouponFixture.ITEM_ID);
		assertEquals("1", fx.redisStock());
		assertEquals(4, fx.rabbit.sends.size());
	}

	@Test
	void consumerRejectsQueuedCouponAfterReceiveEndWithoutStockOrRecord() {
		LocalDateTime now = SeckillCouponFixture.BASE_TIME;
		fx.setCouponWindow(now.minusHours(1), now.plusMinutes(1));
		fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID);
		assertEquals("4", fx.redisStock());

		fx.setNow(now.plusMinutes(1).plusSeconds(1));
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID)), "已截止");
		assertEquals(5, fx.couponRemained());
		assertEquals(0, fx.couponUserCount());
	}

	@Test
	void consumerAcceptsExactlyAtReceiveEndAndNullBounds() {
		LocalDateTime now = SeckillCouponFixture.BASE_TIME;
		fx.setCouponWindow(now.minusHours(1), now);
		fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID));
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));
		LocalDateTime expireAt = fx.sql.queryForObject(
				"SELECT expire_at FROM coupon_user WHERE user_id=? AND coupon_id=?",
				LocalDateTime.class, SeckillCouponFixture.USER_ID, SeckillCouponFixture.COUPON_ID);
		assertEquals(now.plusDays(7), expireAt);

		fx.setCouponWindow(null, null);
		fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(10L, SeckillCouponFixture.ITEM_ID));
		assertEquals(3, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(10L));
	}

	@Test
	void consumerRejectsBeforeStartAndInvalidActivityCouponOrLimitWithoutChanges() {
		LocalDateTime now = SeckillCouponFixture.BASE_TIME;
		long userId = SeckillCouponFixture.USER_ID;
		long itemId = SeckillCouponFixture.ITEM_ID;

		fx.setCouponWindow(now.plusSeconds(1), now.plusHours(1));
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"尚未开始");
		assertUnchanged();

		fx.setCouponWindow(now.minusHours(1), now.plusHours(1));
		fx.setItemStatus(2);
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"秒杀券不存在或已下架");
		assertUnchanged();
		fx.setItemStatus(1);

		fx.setItemActivity(null);
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"活动不存在");
		assertUnchanged();
		fx.setItemActivity(SeckillCouponFixture.ACTIVITY_ID);

		fx.setActivityStatus(2);
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"活动不存在或未上架或未在进行中");
		assertUnchanged();
		fx.setActivityStatus(1);

		fx.setActivityEnd(now.minusSeconds(1));
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"活动不存在或未上架或未在进行中");
		assertUnchanged();
		fx.setActivityEnd(now.plusHours(2));

		fx.setCouponStatus(0);
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"券不存在或未上架");
		assertUnchanged();
		fx.setCouponStatus(1);

		fx.sql.update("INSERT INTO coupon_user(user_id,coupon_id,coupon_type,status,expire_at) VALUES (?,?,2,0,?)",
				userId, SeckillCouponFixture.COUPON_ID, now.plusDays(1));
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"已达限购上限");
		assertEquals(5, fx.couponRemained());
		fx.sql.update("DELETE FROM coupon_user WHERE user_id=?", userId);

		fx.setCouponRemained(0);
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(userId, itemId)),
				"券库存不足");
		assertEquals(0, fx.couponRemained());
		assertEquals(0, fx.couponUserCount());
	}

	@Test
	void consumerConditionalUpdateRejectsWhenCouponExpiresBetweenCheckAndUpdate() {
		CouponMapper real = fx.couponMapper;
		CouponMapper racing = (CouponMapper) Proxy.newProxyInstance(CouponMapper.class.getClassLoader(),
				new Class<?>[]{CouponMapper.class}, (proxy, method, args) -> {
					if ("update".equals(method.getName()) && args != null && args.length == 2) {
						// 模拟预检查通过后、条件扣减前券刚好被改到已截止
						fx.sql.update("UPDATE coupon SET receive_end=? WHERE id=?",
								SeckillCouponFixture.BASE_TIME.minusSeconds(1), SeckillCouponFixture.COUPON_ID);
					}
					try {
						return method.invoke(real, args);
					} catch (InvocationTargetException e) {
						throw e.getCause();
					}
				});
		fx.useCouponMapper(racing);

		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID)), "券库存不足");
		assertEquals(5, fx.couponRemained());
		assertEquals(0, fx.couponUserCount());
	}

	@Test
	void duplicateConsumeAfterIssuedCouponDoesNotDeductAgainOrAddRecord() {
		fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID);
		assertEquals("4", fx.redisStock());
		fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID));
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));

		// 消费者去重失效时重投同一业务请求，服务端仍按限购拒绝，不重复扣券、不重复写入领取记录
		assertBusiness(() -> fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID)), "已达限购上限");
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount(SeckillCouponFixture.USER_ID));
		assertEquals("4", fx.redisStock());
	}

	@Test
	void publisherProbeDistinguishesDeliveredInProgressAndNotDelivered() {
		fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID);
		SeckillCouponFixture.CapturedSend send = fx.rabbit.sends.get(0);
		com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage msg =
				(com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage) send.payload();
		assertNotNull(send.probe());
		assertEquals(com.nex.nexmart.config.RabbitMQConfig.DeliveryState.NOT_DELIVERED, send.probe().probe());

		fx.redis.strings.put(RedisSeckillConstants.SECKILL_MSG_PROCESSING + msg.getMessageId(), "other");
		assertEquals(com.nex.nexmart.config.RabbitMQConfig.DeliveryState.IN_PROGRESS, send.probe().probe());
		fx.redis.strings.remove(RedisSeckillConstants.SECKILL_MSG_PROCESSING + msg.getMessageId());

		fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID, msg.getMessageId()));
		assertEquals(com.nex.nexmart.config.RabbitMQConfig.DeliveryState.DELIVERED, send.probe().probe());
	}

	@Test
	void publisherExhaustionCompensatesCouponRedisOnceAndSupportsDeliveryVerification() {
		LocalDateTime now = SeckillCouponFixture.BASE_TIME;
		fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID);
		assertEquals("4", fx.redisStock());
		assertEquals("1", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		SeckillCouponFixture.CapturedSend send = fx.rabbit.sends.get(0);
		String messageId = ((com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage) send.payload()).getMessageId();

		assertFalse(send.deliveredCheck().getAsBoolean());
		send.onExhausted().run();
		assertEquals("5", fx.redisStock());
		assertEquals("0", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertTrue(fx.redis.strings.containsKey(RedisSeckillConstants.SECKILL_MSG_ABORTED + messageId));
		assertEquals(1, failureNotifications());

		// 重复回调不能再次加库存或重复通知
		send.onExhausted().run();
		assertEquals("5", fx.redisStock());
		assertEquals("0", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertEquals(1, failureNotifications());

		// 已成功发券的标记存在时，核验为已送达且补偿不会撤销已发出的券
		fx.redis.strings.put(RedisSeckillConstants.SECKILL_MSG_DONE + messageId, "1");
		assertTrue(send.deliveredCheck().getAsBoolean());
		send.onExhausted().run();
		assertEquals("5", fx.redisStock());
		assertEquals("0", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertEquals(1, failureNotifications());
	}

	@Test
	void publisherCompensationNeverUndoesAlreadyIssuedCoupon() {
		fx.transactionalService.createCouponOrder(SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID);
		SeckillCouponFixture.CapturedSend send = fx.rabbit.sends.get(0);
		String messageId = ((com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage) send.payload()).getMessageId();
		fx.inTransaction(() -> fx.transactionalService.createCouponOrderAsync(
				SeckillCouponFixture.USER_ID, SeckillCouponFixture.ITEM_ID));
		fx.redis.strings.put(RedisSeckillConstants.SECKILL_MSG_DONE + messageId, "1");

		send.onExhausted().run();
		assertEquals("4", fx.redisStock());
		assertEquals("1", fx.redisUserCount(SeckillCouponFixture.USER_ID));
		assertEquals(4, fx.couponRemained());
		assertEquals(1, fx.couponUserCount());
		assertEquals(0, failureNotifications());
	}

	private long failureNotifications() {
		return fx.session.messages.stream().filter(m -> m.contains("\"success\":false")).count();
	}

	private void assertUnchanged() {
		assertEquals(5, fx.couponRemained());
		assertEquals(0, fx.couponUserCount());
	}

	private static void assertBusiness(org.junit.jupiter.api.function.Executable action, String fragment) {
		BusinessException e = assertThrows(BusinessException.class, action);
		assertTrue(e.getMessage() != null && e.getMessage().contains(fragment),
				"expected message containing [" + fragment + "] but was [" + e.getMessage() + "]");
	}
}
