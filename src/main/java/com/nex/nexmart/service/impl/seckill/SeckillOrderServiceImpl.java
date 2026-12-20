package com.nex.nexmart.service.impl.seckill;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.alibaba.fastjson.JSON;
import com.nex.nexmart.rabbit.mq.message.SeckillProductOrderMessage;
import com.nex.nexmart.common.constant.RabbitMQConstants;
import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.config.RabbitMQConfig;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.mapper.base.CouponMapper;
import com.nex.nexmart.rabbit.mq.message.SeckillCouponMessage;
import com.nex.nexmart.model.dto.seckill.SeckillProductOrderDTO;
import com.nex.nexmart.model.entity.Address;
import com.nex.nexmart.model.entity.coupon.CouponUser;
import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import com.nex.nexmart.model.entity.seckill.SeckillItem;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.service.intf.AddressService;
import com.nex.nexmart.service.intf.seckill.SeckillActivityService;
import com.nex.nexmart.service.intf.seckill.SeckillItemService;
import com.nex.nexmart.service.intf.seckill.SeckillOrderService;
import com.nex.nexmart.service.intf.order.OrderItemService;
import com.nex.nexmart.service.intf.order.OrderService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import com.nex.nexmart.websocket.CsWebSocketSessionManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillOrderServiceImpl implements SeckillOrderService {

	private final SeckillItemService seckillItemService;
	private final SeckillActivityService seckillActivityService;
	private final ProductService productService;
	private final ProductSpecService productSpecService;
	private final OrderService orderService;
	private final OrderItemService orderItemService;
	private final AddressService addressService;
	private final CouponMapper couponMapper;
	private final RabbitMQConfig rabbitMQConfig;
	private final CouponUserMapper couponUserMapper;
	private final RedisTemplate<String, String> redisTemplate;
	private final SeckillActivityMapper activityMapper;
	private final OrderMapper orderMapper;
	private final CsWebSocketSessionManager sessionManager;
	private static final long MSG_STATE_TTL_SECONDS = TimeUnit.DAYS.toSeconds(1);

	// 测试可注入固定时钟，生产使用系统默认时区
	private Clock clock = Clock.systemDefaultZone();

	private static final DefaultRedisScript<Long> SECKILL_LUA_SCRIPT =
			new DefaultRedisScript<>(RedisSeckillConstants.SECKILL_LUA, Long.class);

	private static final DefaultRedisScript<Long> SECKILL_COUPON_COMPENSATE_LUA_SCRIPT =
			new DefaultRedisScript<>(RedisSeckillConstants.SECKILL_COUPON_COMPENSATE_LUA, Long.class);
	private static final DefaultRedisScript<Long> REGISTER_PRODUCT_CLAIM = new DefaultRedisScript<>("""
			redis.call('HSET', KEYS[1], ARGV[1], ARGV[2])
			return redis.call('EXPIREAT', KEYS[1], ARGV[3])
			""", Long.class);

	private LocalDateTime now() {
		return LocalDateTime.now(clock);
	}

	@Override
	@Transactional
	public void createCouponOrder(Long userId, Long seckillItemId) {
		LocalDateTime now = now();
		// 1. 查 seckill_item，校验 status
		SeckillItem item = seckillItemService.getById(seckillItemId);
		if (item == null || !Objects.equals(item.getStatus(), 1)) {
			throw new BusinessException("秒杀券不存在或已下架");
		}

		// 2. 查 seckill_activity，校验 status + phase
		SeckillActivity activity = seckillActivityService.getById(item.getActivityId());
		if (activity == null || !Objects.equals(activity.getStatus(), 1)
				|| now.isBefore(activity.getStartTime())
				|| now.isAfter(activity.getEndTime())) {
			throw new BusinessException("活动不存在或未上架或未在进行中");
		}

		// 3. 查 coupon + 校验领取窗口（入口即在 Redis 占位和发消息前拦截）
		Coupon coupon = couponMapper.selectById(item.getCouponId());
		if (coupon == null || !Objects.equals(coupon.getCouponType(), 2)
				|| !Objects.equals(coupon.getStatus(), 1)) {
			throw new BusinessException("券不存在或未上架");
		}
		ensureCouponReceivable(coupon, now);

		// 4. Redis库存预热（懒加载）
		String stockKey = RedisSeckillConstants.SECKILL_COUPON_STOCK + seckillItemId;
		String userKey = RedisSeckillConstants.SECKILL_COUPON_USERS + seckillItemId;
		if (!Boolean.TRUE.equals(redisTemplate.hasKey(stockKey))) {
			redisTemplate.opsForValue().setIfAbsent(
					stockKey,
					String.valueOf(coupon.getRemained())
			);
		}
		if (!Boolean.TRUE.equals(redisTemplate.hasKey(userKey))) {
			long count = couponUserMapper.countByUserAndCoupon(userId, coupon.getId());
			redisTemplate.opsForHash().put(userKey, String.valueOf(userId), String.valueOf(count));
		}

		// 5.Lua执行
		Long result = redisTemplate.execute(
				SECKILL_LUA_SCRIPT,
				Arrays.asList(stockKey, userKey),
				String.valueOf(userId),
				String.valueOf(coupon.getPerLimit())
		);

		if (result == null || result == -1L) {
			throw new BusinessException("券库存不足");
		}
		if (result == -2L) {
			throw new BusinessException("已达限购上限");
		}

		// 6. 发MQ，异步处理写DB（带 Confirm 重试与结果核验，耗尽时幂等补偿）
		SeckillCouponMessage msg = new SeckillCouponMessage();
		msg.setMessageId(UUID.randomUUID().toString());
		msg.setUserId(userId);
		msg.setSeckillItemId(seckillItemId);
		rabbitMQConfig.sendSeckillMessageWithProbe(
				RabbitMQConstants.SECKILL_ORDER_EXCHANGE,
				RabbitMQConstants.SECKILL_COUPON_ORDER_ROUTING_KEY,
				msg,
				() -> {
					if (compensateCouponClaim(msg)) {
						markCouponAborted(msg);
						if (claimCouponFailureNotification(msg)) {
							sendSeckillResult(userId, false, "抢券失败，请重试");
						}
					}
				},
				() -> {
					if (Boolean.TRUE.equals(redisTemplate.hasKey(
							RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId()))
							|| couponIssuedForMessage(msg.getMessageId())) {
						return RabbitMQConfig.DeliveryState.DELIVERED;
					}
					if (Boolean.TRUE.equals(redisTemplate.hasKey(
							RedisSeckillConstants.SECKILL_MSG_PROCESSING + msg.getMessageId()))) {
						return RabbitMQConfig.DeliveryState.IN_PROGRESS;
					}
					return RabbitMQConfig.DeliveryState.NOT_DELIVERED;
				}
		);
	}

	@Transactional
	public void createCouponOrderAsync(Long userId, Long seckillItemId) {
		createCouponOrderAsync(userId, seckillItemId, null);
	}

	/**
	 * 消费端发券：按业务消息ID幂等，同一消息重复投递只扣减/发放一次；
	 * 已进入补偿终态的消息不允许再次发券。
	 */
	@Transactional
	public void createCouponOrderAsync(Long userId, Long seckillItemId, String messageId) {
		// 1. 幂等：该消息已经成功发券（数据库已提交但 Redis 成功标记丢失时也能识别）
		if (messageId != null) {
			if (couponIssuedForMessage(messageId)) {
				return;
			}
			// 2. 协调发布端/消费端终止：已补偿或已终止的消息重投不得再次发券
			if (Boolean.TRUE.equals(redisTemplate.hasKey(RedisSeckillConstants.SECKILL_MSG_ABORTED + messageId))
					|| Boolean.TRUE.equals(redisTemplate.hasKey(RedisSeckillConstants.SECKILL_MSG_COMPENSATED + messageId))) {
				throw new BusinessException("抢券请求已终止");
			}
		}
		LocalDateTime now = now();
		// 消费端重新读取数据库最新状态，不信任页面、缓存或入队时结果
		SeckillItem item = seckillItemService.getById(seckillItemId);
		if (item == null || !Objects.equals(item.getStatus(), 1)) {
			throw new BusinessException("秒杀券不存在或已下架");
		}
		SeckillActivity activity = seckillActivityService.getById(item.getActivityId());
		if (activity == null || !Objects.equals(activity.getStatus(), 1)
				|| now.isBefore(activity.getStartTime())
				|| now.isAfter(activity.getEndTime())) {
			throw new BusinessException("活动不存在或未上架或未在进行中");
		}
		Coupon coupon = couponMapper.selectById(item.getCouponId());
		if (coupon == null || !Objects.equals(coupon.getCouponType(), 2)
				|| !Objects.equals(coupon.getStatus(), 1)) {
			throw new BusinessException("券不存在或未上架");
		}
		ensureCouponReceivable(coupon, now);

		// DB层面限购兜底校验
		long owned = couponUserMapper.countByUserAndCoupon(userId, coupon.getId());
		if (owned >= coupon.getPerLimit()) {
			throw new BusinessException("已达限购上限");
		}

		// 扣DB库存：把库存、状态、类型与领取窗口放在同一条件更新中
		int rows = couponMapper.update(null,
				new LambdaUpdateWrapper<Coupon>()
						.eq(Coupon::getId, coupon.getId())
						.eq(Coupon::getCouponType, 2)
						.eq(Coupon::getStatus, 1)
						.gt(Coupon::getRemained, 0)
						.and(w -> w.isNull(Coupon::getReceiveStart)
								.or().le(Coupon::getReceiveStart, now))
						.and(w -> w.isNull(Coupon::getReceiveEnd)
								.or().ge(Coupon::getReceiveEnd, now))
						.setSql("remained = remained - 1")
		);
		if (rows == 0) {
			throw new BusinessException("券库存不足");
		}

		// 写coupon_user：显式写入业务消息ID，唯一索引保证并发/重投只成功一次
		CouponUser couponUser = new CouponUser();
		couponUser.setUserId(userId);
		couponUser.setCouponId(coupon.getId());
		couponUser.setCouponType(2);
		couponUser.setStatus(0);
		couponUser.setExpireAt(now.plusDays(coupon.getValidDays()));
		couponUserMapper.insertSeckillCouponUser(couponUser, messageId);
	}

	/**
	 * 该业务消息是否已经成功发放过券（数据库幂等依据）。
	 */
	public boolean couponIssuedForMessage(String messageId) {
		if (messageId == null) {
			return false;
		}
		return couponUserMapper.selectBySeckillMessageId(messageId) != null;
	}

	private void ensureCouponReceivable(Coupon coupon, LocalDateTime now) {
		if (coupon.getReceiveStart() != null && now.isBefore(coupon.getReceiveStart())) {
			throw new BusinessException("优惠券领取尚未开始");
		}
		if (coupon.getReceiveEnd() != null && now.isAfter(coupon.getReceiveEnd())) {
			throw new BusinessException("优惠券领取已截止");
		}
	}

	/**
	 * 秒杀订单券失败补偿：已发券则跳过；同一消息只回滚一次。
	 * 返回 false 表示该消息已成功发券，不应再通知失败。
	 */
	public boolean compensateCouponClaim(SeckillCouponMessage msg) {
		if (msg == null || msg.getMessageId() == null) {
			return true;
		}
		String doneKey = RedisSeckillConstants.SECKILL_MSG_DONE + msg.getMessageId();
		if (Boolean.TRUE.equals(redisTemplate.hasKey(doneKey))) {
			return false;
		}
		// 数据库已提交但 Redis 成功标记丢失时，同样不得补偿已成功发出的券
		if (couponIssuedForMessage(msg.getMessageId())) {
			return false;
		}
		Long result = redisTemplate.execute(
				SECKILL_COUPON_COMPENSATE_LUA_SCRIPT,
				Arrays.asList(
						doneKey,
						RedisSeckillConstants.SECKILL_MSG_COMPENSATED + msg.getMessageId(),
						RedisSeckillConstants.SECKILL_COUPON_STOCK + msg.getSeckillItemId(),
						RedisSeckillConstants.SECKILL_COUPON_USERS + msg.getSeckillItemId()),
				String.valueOf(msg.getUserId()),
				String.valueOf(MSG_STATE_TTL_SECONDS));
		return !Objects.equals(result, -1L);
	}

	/**
	 * 标记该业务请求已终止，迟到/重复消息消费时直接跳过。
	 */
	public void markCouponAborted(SeckillCouponMessage msg) {
		if (msg == null || msg.getMessageId() == null) {
			return;
		}
		redisTemplate.opsForValue().set(
				RedisSeckillConstants.SECKILL_MSG_ABORTED + msg.getMessageId(),
				"1", MSG_STATE_TTL_SECONDS, TimeUnit.SECONDS);
	}

	/**
	 * 同一业务消息只允许发送一次失败通知，避免重投或补偿重试导致重复提示。
	 */
	public boolean claimCouponFailureNotification(SeckillCouponMessage msg) {
		if (msg == null || msg.getMessageId() == null) {
			return true;
		}
		return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(
				RedisSeckillConstants.SECKILL_MSG_FAILED_NOTIFIED + msg.getMessageId(),
				"1", MSG_STATE_TTL_SECONDS, TimeUnit.SECONDS));
	}

	private void sendSeckillResult(Long userId, boolean success, String message) {
		if (sessionManager == null) {
			return;
		}
		sessionManager.sendToUser(userId, JSON.toJSONString(Map.of(
				"type", "SECKILL_RESULT",
				"success", success,
				"message", message
		)));
	}

	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void createProductOrder(Long userId, SeckillProductOrderDTO dto) {
		SeckillItem candidate = seckillItemService.getById(dto.getSeckillItemId());
		if (candidate == null || candidate.getActivityId() == null) throw new BusinessException("秒杀商品未绑定活动");
		ProductBinding binding = lockProductBinding(candidate.getActivityId(), candidate.getId());
		ensureSelling(binding, candidate.getReservationId());
		SeckillItem item = binding.item();
		if (findAddress(userId, dto.getAddressId()) == null) {
			throw new BusinessException("收货地址不存在");
		}

		String pendingKey = RedisSeckillConstants.SECKILL_PRODUCT_PENDING + item.getReservationId();
		var pending = redisTemplate.<String, String>opsForHash();
		List<String> usersInFlight = pending.values(pendingKey);
		if (item.getSeckillStock() <= usersInFlight.size()) throw new BusinessException("秒杀库存不足");
		String user = String.valueOf(userId);
		long pendingForUser = usersInFlight.stream().filter(user::equals).count();
		if (orderMapper.countByUserAndSeckillReservation(userId, item.getReservationId()) + pendingForUser >= item.getPerLimit()) {
			throw new BusinessException("已达限购上限");
		}

		SeckillProductOrderMessage msg = new SeckillProductOrderMessage();
		msg.setMessageId(UUID.randomUUID().toString());
		msg.setUserId(userId);
		msg.setSeckillItemId(item.getId());
		msg.setActivityId(binding.activity().getId());
		msg.setReservationId(item.getReservationId());
		msg.setSkuId(item.getProductSpecId());
		msg.setAddressId(dto.getAddressId());
		// Redis 只记录在途请求。已落单数量及取消归还以数据库为准。
		try {
			ensureSelling(binding, msg.getReservationId());
			long expiry = binding.activity().getEndTime().plusDays(1).atZone(ZoneId.systemDefault()).toEpochSecond();
			if (!Objects.equals(1L, redisTemplate.execute(REGISTER_PRODUCT_CLAIM, List.of(pendingKey),
					msg.getMessageId(), user, String.valueOf(expiry)))) {
				throw new BusinessException("暂时无法登记抢购请求，请重试");
			}
			rabbitMQConfig.sendSeckillMessage(
					RabbitMQConstants.SECKILL_ORDER_EXCHANGE,
					RabbitMQConstants.SECKILL_PRODUCT_ORDER_ROUTING_KEY,
					msg,
					() -> {
						releaseProductClaim(msg);
						sendSeckillResult(userId, false, "抢购失败，请重试");
					},
					() -> productOrderExists(orderNoFor(msg.getMessageId())));
		} catch (RuntimeException e) {
			releaseProductClaim(msg);
			throw e;
		}
	}

	private String orderNoFor(String messageId) {
		return "SK" + UUID.fromString(messageId).toString().replace("-", "");
	}

	public void releaseProductClaim(SeckillProductOrderMessage msg) {
		if (msg.getReservationId() != null && msg.getMessageId() != null) {
			// HDEL 不创建已消失的 key，也不会写入另一轮绑定。
			redisTemplate.opsForHash().delete(RedisSeckillConstants.SECKILL_PRODUCT_PENDING + msg.getReservationId(),
					msg.getMessageId());
		}
	}

	private ProductBinding lockProductBinding(Long activityId, Long itemId) {
		if (activityId == null) {
			throw new BusinessException("历史秒杀绑定缺少预占记录，请联系管理员核对");
		}
		SeckillActivity activity = activityMapper.selectForUpdate(activityId);
		return new ProductBinding(activity, seckillItemService.lockItem(itemId));
	}

	private void ensureSelling(ProductBinding binding, String reservationId) {
		if (reservationId == null) throw new BusinessException("历史秒杀绑定缺少预占记录，请联系管理员核对");
		SeckillActivity activity = binding.activity();
		SeckillItem item = binding.item();
		LocalDateTime now = now();
		if (activity == null || !Objects.equals(activity.getActivityType(), 1) || !Objects.equals(activity.getStatus(), 1)
				|| now.isBefore(activity.getStartTime()) || !now.isBefore(activity.getEndTime())
				|| item == null || !Objects.equals(item.getActivityId(), activity.getId()) || !Objects.equals(item.getItemType(), 1)
				|| !Objects.equals(item.getStatus(), 1) || !Objects.equals(item.getReservationId(), reservationId)
				|| !Boolean.FALSE.equals(item.getStockSettled())) {
			throw new BusinessException("秒杀活动已结束、停用或绑定已变更");
		}
	}

	private record ProductBinding(SeckillActivity activity, SeckillItem item) {}

	private Address findAddress(Long userId, Long addressId) {
		return addressService.lambdaQuery().eq(Address::getId, addressId).eq(Address::getUserId, userId).one();
	}

	private boolean productOrderExists(String orderNo) {
		return orderService.lambdaQuery().eq(Order::getOrderNo, orderNo).exists();
	}

	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void createProductOrderAsync(SeckillProductOrderMessage msg) {
		String orderNo = orderNoFor(msg.getMessageId());
		if (productOrderExists(orderNo)) {
			SeckillCache.afterCommit(() -> releaseProductClaim(msg));
			return;
		}
		ProductBinding binding = lockProductBinding(msg.getActivityId(), msg.getSeckillItemId());
		if (productOrderExists(orderNo)) {
			SeckillCache.afterCommit(() -> releaseProductClaim(msg));
			return;
		}
		ensureSelling(binding, msg.getReservationId());

		Long userId = msg.getUserId();
		SeckillItem item = binding.item();
		String pendingKey = RedisSeckillConstants.SECKILL_PRODUCT_PENDING + item.getReservationId();
		if (!String.valueOf(userId).equals(redisTemplate.<String, String>opsForHash().get(pendingKey, msg.getMessageId()))) {
			throw new BusinessException("抢购请求已失效");
		}
		if (orderMapper.countByUserAndSeckillReservation(userId, item.getReservationId()) >= item.getPerLimit()) {
			throw new BusinessException("已达限购上限");
		}

		Product product = productService.lambdaQuery().eq(Product::getId, item.getProductId()).last("FOR UPDATE").one();
		if (product == null) throw new BusinessException("商品不存在");
		if (!Objects.equals(msg.getSkuId(), item.getProductSpecId())
				|| Objects.equals(product.getHasSpec(), 1) != (msg.getSkuId() != null)) {
			throw new BusinessException("秒杀商品规格已失效");
		}

		// 2. 查规格（绑定秒杀活动已预占了库存，不再扣）
		ProductSpec spec = null;
		if (msg.getSkuId() != null) {
			spec = productSpecService.getById(msg.getSkuId());
			if (spec == null || !Objects.equals(spec.getProductId(), product.getId())) {
				throw new BusinessException("秒杀商品规格已失效");
			}
		}

		// 3. 查收货地址
		Address address = findAddress(userId, msg.getAddressId());
		if (address == null) throw new BusinessException("收货地址不存在");
		ensureSelling(binding, msg.getReservationId());
		if (!seckillItemService.lambdaUpdate().eq(SeckillItem::getId, item.getId())
				.eq(SeckillItem::getReservationId, item.getReservationId())
				.eq(SeckillItem::getStockSettled, false)
				.gt(SeckillItem::getSeckillStock, 0)
				.setSql("seckill_stock = seckill_stock - 1").update()) {
			throw new BusinessException("秒杀库存不足");
		}

		// 耐久幂等键复用订单号唯一约束，重复投递不会重复扣库存。
		Order order = new Order();
		order.setOrderNo(orderNo);
		order.setUserId(userId);
		order.setAddressId(address.getId());
		order.setStatus(1);
		order.setPayStatus(0);
		order.setSeckillItemId(item.getId());
		order.setSeckillActivityId(binding.activity().getId());
		order.setSeckillReservationId(item.getReservationId());
		BigDecimal originalAmount = product.getPrice();
		BigDecimal seckillPrice = item.getSeckillPrice();
		order.setOriginalAmount(originalAmount);
		order.setSeckillDiscount(originalAmount.subtract(seckillPrice));
		order.setFinalAmount(seckillPrice);
		order.setReceiverName(address.getReceiverName());
		order.setReceiverPhone(address.getReceiverPhone());
		order.setAddress(address.getProvince() + address.getCity() + address.getDistrict() + address.getDetailAddress());
		order.setPromotionTotalDiscount(null);
		order.setProductCouponTotalDiscount(null);
		order.setOrderCouponDiscount(null);
		order.setOrderCouponName(null);
		if (!orderService.save(order)) throw new BusinessException("创建秒杀订单失败");

		// 5. 生成订单项
		OrderItem orderItem = new OrderItem();
		orderItem.setOrderId(order.getId());
		orderItem.setProductId(product.getId());
		orderItem.setProductName(product.getName());
		orderItem.setPrice(originalAmount);
		orderItem.setSeckillPrice(seckillPrice);
		orderItem.setSeckillName(binding.activity().getName());
		orderItem.setQuantity(1);
		orderItem.setSpecName(spec != null ? spec.getSpecName() : null);
		orderItem.setCoverUrl(product.getCoverUrl());
		orderItem.setPromotionalPrice(null);
		orderItem.setCouponDiscount(null);
		orderItem.setPromotionName(null);
		orderItem.setCouponName(null);
		if (!orderItemService.save(orderItem)) throw new BusinessException("创建秒杀订单明细失败");

		// 6. 发超时取消订单的MQ（带 Confirm 重试，防止消息丢失）
		SeckillCache.afterCommit(() -> releaseProductClaim(msg));
		SeckillCache.afterCommit(() -> rabbitMQConfig.sendOrderTimeoutMessage(order.getId()));
	}
}
