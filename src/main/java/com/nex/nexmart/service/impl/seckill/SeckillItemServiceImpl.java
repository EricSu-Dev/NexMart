package com.nex.nexmart.service.impl.seckill;

import com.alibaba.fastjson.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.common.constant.RedisSeckillConstants;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.dto.seckill.AddSeckillItemDTO;
import com.nex.nexmart.model.dto.seckill.BindSeckillItemDTO;
import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import com.nex.nexmart.model.entity.seckill.SeckillItem;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.model.vo.seckill.SeckillCouponItemVO;
import com.nex.nexmart.model.vo.seckill.SeckillProductItemVO;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import com.nex.nexmart.service.intf.seckill.SeckillItemService;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.service.intf.coupon.CouponService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
* @author Eric
*  针对表【seckill_item(秒杀商品表)】的数据库操作Service实现
*  2026-04-13 16:10:37
*/
@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillItemServiceImpl extends ServiceImpl<SeckillItemMapper, SeckillItem> implements SeckillItemService {

	private final CouponService couponService;
	private final ProductService productService;
	private final SeckillActivityMapper activityMapper;
	private final OrderMapper orderMapper;
	private final CouponUserMapper couponUserMapper;
	private final ProductSpecService productSpecService;
	private final TransactionTemplate transactionTemplate;
	private final RedisTemplate<String,String> redisTemplate;

	private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT =
			new DefaultRedisScript<>(RedisSeckillConstants.RELEASE_LOCK_SCRIPT, Long.class);

	@Override
	public PageResult<SeckillProductItemVO> productList(Integer current, Integer size, Boolean onlyUnbound, Long activityId, boolean bindingCandidates) {
		Page<SeckillProductItemVO> pageParam = new Page<>(current, size);
		IPage<SeckillProductItemVO> IPage = baseMapper.productList(pageParam, onlyUnbound, activityId, bindingCandidates);
		return PageResult.of(IPage);
	}

	@Override
	public PageResult<SeckillCouponItemVO> couponList(Integer current, Integer size, Boolean onlyUnbound, Long activityId, boolean bindingCandidates) {
		Page<SeckillCouponItemVO> pageParam = new Page<>(current, size);
		LocalDateTime bindingAt = bindingCandidates ? LocalDateTime.now() : null;
		IPage<SeckillCouponItemVO> IPage = baseMapper.couponList(pageParam, onlyUnbound, activityId, bindingAt);
		return PageResult.of(IPage);
	}

	@Override
	@Transactional
	public void addItem(AddSeckillItemDTO dto) {
		// 校验
		if (dto.getItemType() == 1) {
			if (dto.getProductId() == null || dto.getSeckillPrice() == null) {
				throw new BusinessException("商品类型必须填写商品ID和秒杀价");
			}
			Product product = productService.getById(dto.getProductId());
			if(product == null){
				throw new BusinessException("商品不存在,请检查商品ID");
			}
			if(product.getStatus().equals(0)||product.getStatus().equals(2)){
				throw new BusinessException("商品已下架或售空,请先上架或添加库存");
			}
			if(product.getStock()< dto.getSeckillStock()){
				throw new BusinessException("秒杀库存不能大于商品库存");
			}
			if(product.getPrice().compareTo(dto.getSeckillPrice())<0){
				throw new BusinessException("秒杀价不能高于商品价格");
			}
			if(product.getHasSpec()==1){
				if (dto.getProductSpecId()== null) {
					throw new BusinessException("商品有规格,请选择商品规格");
				}
				ProductSpec productSpec = productSpecService.getById(dto.getProductSpecId());
				if (productSpec == null || !Objects.equals(productSpec.getProductId(), product.getId())) {
					throw new BusinessException("商品规格不存在,请检查商品规格ID");
				}
				if(dto.getSeckillStock().compareTo(productSpec.getStock())>0){
					throw new BusinessException("秒杀库存不能大于商品规格库存");
				}
			}

			Long count = lambdaQuery().eq(SeckillItem::getProductId, dto.getProductId()).count();
			if (count > 0) {
				throw new BusinessException("该商品已添加到秒杀项中");
			}
		} else if (dto.getItemType() == 2) {
			if (dto.getCouponId() == null) {
				throw new BusinessException("优惠券类型必须填写券ID");
			}
			Coupon coupon = couponService.lambdaQuery().eq(Coupon::getId, dto.getCouponId()).one();
			if(coupon == null||coupon.getCouponType() != 2){
				throw new BusinessException("该订单券不存在或不是订单券");
			}
			if(coupon.getStatus().equals(0)){
				throw new BusinessException("该订单券已下架,请先上架");
			}
			if(coupon.getReceiveChannel()!=null){
				throw new BusinessException("该订单券已绑定领取渠道!");
			}
			//绑定渠道
			couponService.lambdaUpdate().eq(Coupon::getId, coupon.getId()).set(Coupon::getReceiveChannel,3).update();
		}

		SeckillItem item = new SeckillItem();
		BeanUtils.copyProperties(dto, item);
		item.setSoldCount(0);
		item.setStatus(1);
		save(item);
	}

	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void removeItem(Long id) {
		SeckillItem item = lockItem(id);
		if (item == null) throw new BusinessException("秒杀项不存在");
		// 活动已被删除时残留的 activity_id 视为未绑定，与列表展示保持一致。
		if (isBoundToExistingActivity(item)) throw new BusinessException("请先解除活动绑定后再删除秒杀项");
		if (Objects.equals(item.getItemType(), 1)) {
			ensureNoOrderWork(item);
			if (Objects.equals(item.getStatus(), 1)) throw new BusinessException("请先下架秒杀商品再删除");
		} else if (Objects.equals(item.getStatus(), 2)) {
			throw new BusinessException("上架的商品不允许删除,请先下架");
		}
		if (!removeById(id)) throw new BusinessException("秒杀项删除失败，请刷新后重试");
		if (item.getCouponId() != null) {
			couponService.lambdaUpdate().eq(Coupon::getId, item.getCouponId()).set(Coupon::getReceiveChannel, null).update();
		}
	}

	@Override
	public SeckillItem lockItem(Long id) {
		return baseMapper.selectForUpdate(id);
	}

	/**
	 * 仅当秒杀项指向的活动仍然存在时才视为已绑定；历史遗留的失效 activity_id 一律按未绑定处理。
	 */
	private boolean isBoundToExistingActivity(SeckillItem item) {
		return item.getActivityId() != null && activityMapper.selectById(item.getActivityId()) != null;
	}

	private void ensureNoOrderWork(SeckillItem item) {
		if (orderMapper.selectUnfinishedSeckillOrder(item.getId()) != null) {
			throw new BusinessException("秒杀项还有待付款、待发货或待收货订单，请处理完这些订单后再操作");
		}
		if (item.getReservationId() != null && redisTemplate.opsForHash()
				.size(RedisSeckillConstants.SECKILL_PRODUCT_PENDING + item.getReservationId()) > 0) {
			throw new BusinessException("秒杀项还有正在处理的抢购请求，请稍后重试");
		}
	}

	@Override
	@Transactional
	public void updateItem(Long id, BigDecimal seckillPrice,Integer perLimit){
		SeckillItem item = lockItem(id);
		if (item == null) throw new BusinessException("秒杀商品不存在");
		if (isBoundToExistingActivity(item)) {
			throw new BusinessException("已绑定活动商品不允许修改,请先解除绑定");
		}
		if(item.getStatus()==1){
			throw  new BusinessException("秒杀商品项已上架,请先下架");
		}
		Product product = productService.getById(item.getProductId());
		if(product == null){
			throw new BusinessException("商品不存在,请检查商品ID");
		}
		if(seckillPrice.compareTo(product.getPrice())>0){
			throw new BusinessException("秒杀价不能高于商品价格");
		}
		lambdaUpdate().eq(SeckillItem::getId, id)
				.set(SeckillItem::getSeckillPrice, seckillPrice)
				.set(SeckillItem::getPerLimit, perLimit)
				.update();
		redisTemplate.delete(RedisSeckillConstants.SECKILL_PRODUCT_LIST + item.getActivityId());
	}

	@Override
	@Transactional
	public void updateStatus(Long id, Integer status) {
		SeckillItem item = lockItem(id);
		if (item == null) throw new BusinessException("秒杀商品不存在");
		if (!lambdaUpdate().eq(SeckillItem::getId, id).set(SeckillItem::getStatus, status).update()) {
			throw new BusinessException("秒杀项状态更新失败");
		}
		if (isBoundToExistingActivity(item)) invalidateItems(item.getItemType(), item.getActivityId());
	}

	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void bindActivity(BindSeckillItemDTO dto) {
		SeckillActivity activity = activityMapper.selectForUpdate(dto.getActivityId());
		if (activity == null) throw new BusinessException("活动不存在");
		Set<Long> ids = new LinkedHashSet<>(dto.getItemIds());
		if (ids.isEmpty()) return;

		boolean productActivity = Objects.equals(activity.getActivityType(), 1);
		if (productActivity && !activity.getEndTime().isAfter(LocalDateTime.now())) {
			throw new BusinessException("已结束的活动不能绑定商品，请新建活动");
		}
		List<SeckillItem> items = lambdaQuery().in(SeckillItem::getId, ids)
				.orderByAsc(SeckillItem::getId).last("FOR UPDATE").list();
		if (items.size() != ids.size()) throw new BusinessException("部分秒杀项不存在，请刷新后重试");
		for (SeckillItem item : items) {
			if (!Objects.equals(item.getItemType(), activity.getActivityType())) {
				throw new BusinessException("秒杀项类型与活动类型不一致");
			}
			if (isBoundToExistingActivity(item) || !Objects.equals(item.getStatus(), 1)) {
				throw new BusinessException("请选择已上架且未绑定的秒杀项");
			}
			if (productActivity) {
				ensureNoOrderWork(item);
				if (remainingStock(item) <= 0) throw new BusinessException("秒杀项没有可预占数量，请配置有库存的秒杀项");
			} else {
				Coupon coupon = couponService.getById(item.getCouponId());
				if (coupon == null) throw new BusinessException("秒杀项关联的订单券不存在");
				if (coupon.getReceiveEnd() == null || !coupon.getReceiveEnd().isAfter(LocalDateTime.now())) {
					throw new BusinessException("订单券【" + coupon.getName() + "】已过领取截止时间，无法绑定");
				}
				if (coupon.getReceiveEnd().isBefore(activity.getStartTime())) {
					throw new BusinessException("订单券【" + coupon.getName() + "】的领取截止时间早于活动开始时间");
				}
			}
		}

		// 商品主表先于规格行更新，多商品统一按商品 ID 加锁。
		if (productActivity) items.sort(Comparator.comparing(SeckillItem::getProductId).thenComparing(SeckillItem::getId));
		for (SeckillItem item : items) {
			var update = lambdaUpdate().eq(SeckillItem::getId, item.getId());
			if (item.getActivityId() == null) {
				update.isNull(SeckillItem::getActivityId);
			} else {
				// 失效的旧 activity_id 允许被本次绑定覆盖。
				update.eq(SeckillItem::getActivityId, item.getActivityId());
			}
			update.set(SeckillItem::getActivityId, activity.getId());
			if (productActivity) {
				updateProductStock(item, -remainingStock(item));
				update.set(SeckillItem::getReservationId, UUID.randomUUID().toString())
						.set(SeckillItem::getStockSettled, false);
			}
			if (!update.update()) throw new BusinessException("秒杀项绑定状态已变化，请刷新后重试");
		}
		invalidateItems(activity.getActivityType(), activity.getId());
	}

	@Override
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void deleteBind(BindSeckillItemDTO dto) {
		SeckillActivity activity = activityMapper.selectForUpdate(dto.getActivityId());
		if (activity == null) throw new BusinessException("活动不存在");
		Set<Long> ids = new LinkedHashSet<>(dto.getItemIds());
		if (ids.isEmpty()) return;
		List<SeckillItem> items = lambdaQuery().eq(SeckillItem::getActivityId, activity.getId())
				.in(SeckillItem::getId, ids).orderByAsc(SeckillItem::getId).last("FOR UPDATE").list();
		if (items.size() != ids.size()) throw new BusinessException("秒杀项绑定状态已变化，请刷新后重试");
		boolean productActivity = Objects.equals(activity.getActivityType(), 1);
		if (productActivity) {
			for (SeckillItem item : items) {
				ensureNoOrderWork(item);
				if ((item.getReservationId() == null || item.getStockSettled() == null) && remainingStock(item) > 0) {
					throw new BusinessException("无法确认历史秒杀库存是否已归还，请先核对库存再解除绑定");
				}
			}
			items.sort(Comparator.comparing(SeckillItem::getProductId).thenComparing(SeckillItem::getId));
		}
		for (SeckillItem item : items) {
			if (productActivity && Boolean.FALSE.equals(item.getStockSettled()) && remainingStock(item) > 0) {
				updateProductStock(item, remainingStock(item));
			}
			var update = lambdaUpdate().eq(SeckillItem::getId, item.getId())
					.eq(SeckillItem::getActivityId, activity.getId())
					.set(SeckillItem::getActivityId, null);
			if (productActivity) {
				// 解绑后余量只是下次配置数量，新的绑定必须重新预占。
				update.set(SeckillItem::getReservationId, null).set(SeckillItem::getStockSettled, null);
			}
			if (!update.update()) throw new BusinessException("秒杀项绑定状态已变化，请刷新后重试");
		}
		invalidateItems(activity.getActivityType(), activity.getId());
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void restoreCancelledProductOrder(Order order, OrderItem orderItem) {
		if (order.getSeckillActivityId() == null || order.getSeckillReservationId() == null) {
			throw new BusinessException("历史秒杀订单缺少预占记录，请联系管理员核对库存后取消");
		}
		// 与到期、解绑、绑定和异步下单共用活动 → 秒杀项的锁顺序。
		SeckillActivity activity = activityMapper.selectForUpdate(order.getSeckillActivityId());
		SeckillItem item = lockItem(order.getSeckillItemId());
		Integer quantity = orderItem.getQuantity();
		if (activity == null || !Objects.equals(activity.getActivityType(), 1) || item == null
				|| !Objects.equals(item.getActivityId(), activity.getId())
				|| !Objects.equals(item.getReservationId(), order.getSeckillReservationId())
				|| !Objects.equals(item.getItemType(), 1)
				|| !Objects.equals(item.getProductId(), orderItem.getProductId())
				|| item.getStockSettled() == null || quantity == null || quantity <= 0) {
			throw new BusinessException("秒杀库存归属已变化，请联系管理员核对后取消");
		}
		if (item.getStockSettled()) {
			updateProductStock(item, quantity);
		} else if (!lambdaUpdate().eq(SeckillItem::getId, item.getId())
				.eq(SeckillItem::getReservationId, item.getReservationId())
				.eq(SeckillItem::getStockSettled, false)
				.setSql("seckill_stock = seckill_stock + " + quantity).update()) {
			throw new BusinessException("秒杀库存归还失败，请重试");
		}
		invalidateItems(1, activity.getId());
	}

	private int remainingStock(SeckillItem item) {
		return Objects.requireNonNullElse(item.getSeckillStock(), 0);
	}

	private void updateProductStock(SeckillItem item, int delta) {
		Long productId = item.getProductId();
		Long specId = item.getProductSpecId();
		if (!productService.lambdaUpdate().eq(Product::getId, productId)
				.eq(Product::getHasSpec, specId == null ? 0 : 1)
				.ge(delta < 0, Product::getStock, -delta)
				.setSql("stock = stock + (" + delta + ")").update()) {
			throw new BusinessException("商品库存更新失败，请核对库存与规格模式");
		}
		if (specId != null && !productSpecService.lambdaUpdate()
				.eq(ProductSpec::getId, specId).eq(ProductSpec::getProductId, productId)
				.ge(delta < 0, ProductSpec::getStock, -delta)
				.setSql("stock = stock + (" + delta + ")").update()) {
			throw new BusinessException("秒杀规格库存更新失败，请核对商品规格");
		}
		if (delta > 0) {
			productService.lambdaUpdate().eq(Product::getId, productId)
					.eq(Product::getStatus, ProductStatusConstant.SOLD_OUT)
					.gt(Product::getStock, 0)
					.set(Product::getStatus, ProductStatusConstant.LISTED).update();
		}
	}

	private void invalidateItems(Integer type, Long activityId) {
		String prefix = Objects.equals(type, 1)
				? RedisSeckillConstants.SECKILL_PRODUCT_LIST : RedisSeckillConstants.SECKILL_COUPON_LIST;
		SeckillCache.afterCommit(() -> redisTemplate.delete(prefix + activityId));
	}

	@Override
	@SuppressWarnings("BusyWait")
	public List<SeckillProductItemVO> productListByActivity(Long activityId, Long userId) {
		String cacheKey = RedisSeckillConstants.SECKILL_PRODUCT_LIST + activityId;
		String lockKey = RedisSeckillConstants.SECKILL_PRODUCT_LIST_LOCK + activityId;
		String requestId = UUID.randomUUID().toString();
		while (true) {
			// 1. 查缓存
			String cached = redisTemplate.opsForValue().get(cacheKey);
			if (cached != null) {
				if ("[]".equals(cached)) return Collections.emptyList();
				List<SeckillProductItemVO> list = JSON.parseArray(cached, SeckillProductItemVO.class);
				fillProductPurchased(list, userId);
				return list;
			}

			// 2. 抢互斥锁
			Boolean locked = redisTemplate.opsForValue()
					.setIfAbsent(lockKey, requestId, 10, TimeUnit.SECONDS);

			if (!Boolean.TRUE.equals(locked)) {
				try { Thread.sleep(50); } catch (InterruptedException ignored) {}
				continue;
			}

			try {
				// 3. 双重检查
				cached = redisTemplate.opsForValue().get(cacheKey);
				if (cached != null) {
					if ("[]".equals(cached)) return Collections.emptyList();
					List<SeckillProductItemVO> list = JSON.parseArray(cached, SeckillProductItemVO.class);
					fillProductPurchased(list, userId);
					return list;
				}

				// 4. 查DB
				List<SeckillProductItemVO> list = baseMapper.productListByActivity(activityId, userId);

				// 5. 写缓存（空值短TTL防穿透，正常值随机TTL防雪崩）
				if (list == null || list.isEmpty()) {
					redisTemplate.opsForValue().set(cacheKey, "[]", 2, TimeUnit.MINUTES);
					return Collections.emptyList();
				}
				redisTemplate.opsForValue().set(
						cacheKey,
						JSON.toJSONString(list),
						5 + new Random().nextInt(3),
						TimeUnit.MINUTES
				);

				// 6. 实时填充purchased
				fillProductPurchased(list, userId);
				return list;
			} finally {
				redisTemplate.execute(RELEASE_LOCK_SCRIPT,
						Collections.singletonList(lockKey), requestId);
			}
		}
	}



	@Override
	@SuppressWarnings("BusyWait")
	public List<SeckillCouponItemVO> couponListByActivity(Long activityId, Long userId) {
		String cacheKey = RedisSeckillConstants.SECKILL_COUPON_LIST + activityId;
		String lockKey = RedisSeckillConstants.SECKILL_COUPON_LIST_LOCK + activityId;
		String requestId = UUID.randomUUID().toString();

		while (true) {
			// 1. 查缓存
			String cached = redisTemplate.opsForValue().get(cacheKey);
			if (cached != null) {
				if ("[]".equals(cached)) return Collections.emptyList();
				List<SeckillCouponItemVO> list = JSON.parseArray(cached, SeckillCouponItemVO.class);
				list = filterCouponsByTime(list);
				if (list.isEmpty()) return Collections.emptyList();
				fillCouponPurchased(list, userId);
				return list;
			}

			// 2. 抢互斥锁
			Boolean locked = redisTemplate.opsForValue()
					.setIfAbsent(lockKey, requestId, 10, TimeUnit.SECONDS);

			if (!Boolean.TRUE.equals(locked)) {
				try { Thread.sleep(50); } catch (InterruptedException ignored) {}
				continue;
			}

			try {
				// 3. 双重检查
				cached = redisTemplate.opsForValue().get(cacheKey);
				if (cached != null) {
					if ("[]".equals(cached)) return Collections.emptyList();
					List<SeckillCouponItemVO> list = JSON.parseArray(cached, SeckillCouponItemVO.class);
					list = filterCouponsByTime(list);
					if (list.isEmpty()) return Collections.emptyList();
					fillCouponPurchased(list, userId);
					return list;
				}

				// 4. 查DB
				List<SeckillCouponItemVO> list = baseMapper.couponListByActivity(activityId, userId);

				// 5. 写缓存（空值短TTL防穿透，全量数据随机TTL防雪崩）
				if (list == null || list.isEmpty()) {
					redisTemplate.opsForValue().set(cacheKey, "[]", 2, TimeUnit.MINUTES);
					return Collections.emptyList();
				}
				redisTemplate.opsForValue().set(
						cacheKey,
						JSON.toJSONString(list),
						5 + new Random().nextInt(3),
						TimeUnit.MINUTES
				);

				// 6. 时间过滤 + 实时填充purchased
				list = filterCouponsByTime(list);
				fillCouponPurchased(list, userId);
				return list;
			} finally {
				redisTemplate.execute(RELEASE_LOCK_SCRIPT,
						Collections.singletonList(lockKey), requestId);
			}
		}
	}

	private List<SeckillCouponItemVO> filterCouponsByTime(List<SeckillCouponItemVO> list) {
		LocalDateTime now = LocalDateTime.now();
		return list.stream()
				.filter(item -> !now.isBefore(item.getCouponReceiveStart())
						&& !now.isAfter(item.getCouponReceiveEnd()))
				.collect(Collectors.toList());
	}

	// 批量填充purchased（一条SQL替代N次循环查询）
	private void fillProductPurchased(List<SeckillProductItemVO> list, Long userId) {
		if (list.isEmpty()) return;
		List<Long> itemIds = list.stream().map(SeckillProductItemVO::getId).toList();
		Map<Long, Long> countMap = new HashMap<>();
		for (Map<String, Object> row : orderMapper.countByUserAndSeckillItems(userId, itemIds)) {
			Long seckillItemId = ((Number) row.get("seckill_item_id")).longValue();
			Long cnt = ((Number) row.get("cnt")).longValue();
			countMap.put(seckillItemId, cnt);
		}
		list.forEach(item -> {
			long bought = countMap.getOrDefault(item.getId(), 0L);
			item.setPurchased(bought >= item.getPerLimit());
		});
	}

	private void fillCouponPurchased(List<SeckillCouponItemVO> list, Long userId) {
		if (list.isEmpty()) return;
		List<Long> couponIds = list.stream().map(SeckillCouponItemVO::getCouponId).toList();
		Map<Long, Long> countMap = new HashMap<>();
		for (Map<String, Object> row : couponUserMapper.countByUserAndCoupons(userId, couponIds)) {
			Long couponId = ((Number) row.get("coupon_id")).longValue();
			Long cnt = ((Number) row.get("cnt")).longValue();
			countMap.put(couponId, cnt);
		}
		list.forEach(item -> {
			long owned = countMap.getOrDefault(item.getCouponId(), 0L);
			item.setPurchased(owned >= item.getCouponPerLimit());
		});
	}

	@Scheduled(fixedDelay = 60000)
	public void returnExpiredActivityStock() {
		LocalDateTime now = LocalDateTime.now();
		for (Long activityId : activityMapper.selectExpiredProductActivityIds(now)) {
			try {
				transactionTemplate.executeWithoutResult(status -> settleExpiredActivity(activityId, now));
			} catch (RuntimeException e) {
				log.warn("秒杀库存到期清算失败，稍后重试 activityId={}", activityId, e);
			}
		}
	}

	void settleExpiredActivity(Long activityId, LocalDateTime now) {
		SeckillActivity activity = activityMapper.selectForUpdate(activityId);
		if (activity == null || !Objects.equals(activity.getActivityType(), 1)
				|| activity.getEndTime().isAfter(now)) return;
		List<SeckillItem> items = lambdaQuery().eq(SeckillItem::getActivityId, activityId)
				.eq(SeckillItem::getItemType, 1)
				.orderByAsc(SeckillItem::getId).last("FOR UPDATE").list();
		items.sort(Comparator.comparing(SeckillItem::getProductId, Comparator.nullsLast(Comparator.naturalOrder()))
				.thenComparing(SeckillItem::getId));
		boolean hasLegacyBinding = false;
		for (SeckillItem item : items) {
			if (item.getReservationId() == null || item.getStockSettled() == null) {
				hasLegacyBinding = true;
				if (remainingStock(item) > 0) log.warn("历史秒杀库存待核对 activityId={}, itemId={}", activityId, item.getId());
				continue;
			}
			if (item.getStockSettled()) continue;
			if (remainingStock(item) > 0) updateProductStock(item, remainingStock(item));
			if (!lambdaUpdate().eq(SeckillItem::getId, item.getId())
					.eq(SeckillItem::getReservationId, item.getReservationId())
					.eq(SeckillItem::getStockSettled, false)
					.set(SeckillItem::getSeckillStock, 0)
					.set(SeckillItem::getStockSettled, true).update()) {
				throw new BusinessException("秒杀库存状态已变化，请重试归还");
			}
		}
		if (!hasLegacyBinding && Objects.equals(activity.getStatus(), 1) && activityMapper.update(null,
				new LambdaUpdateWrapper<SeckillActivity>().eq(SeckillActivity::getId, activityId)
						.eq(SeckillActivity::getStatus, 1).set(SeckillActivity::getStatus, 2)) != 1) {
			throw new BusinessException("秒杀活动状态已变化，请重试归还");
		}
		invalidateItems(1, activityId);
		SeckillCache.afterCommit(() -> redisTemplate.delete(RedisSeckillConstants.SECKILL_ACTIVITY + 1));
	}

	@Scheduled(fixedDelay = 60000) // 每分钟执行一次
	public void returnExpiredCouponActivityStock() {
		// 查出所有已过期且未处理的秒杀券活动
		List<SeckillActivity> expiredActivities = activityMapper.selectList(
				new LambdaQueryWrapper<SeckillActivity>()
						.eq(SeckillActivity::getStatus, 1)
						.eq(SeckillActivity::getActivityType, 2)
						.lt(SeckillActivity::getEndTime, LocalDateTime.now())
		);

		for (SeckillActivity activity : expiredActivities) {
			// 查出该活动下所有券项
			List<SeckillItem> items = lambdaQuery()
					.eq(SeckillItem::getActivityId, activity.getId())
					.eq(SeckillItem::getItemType, 2)
					.list();

			// 删除该活动下所有秒杀券的Redis库存和限购计数
			// 券类型不预占库存（coupon.remained 本身即实时剩余），无需归还DB库存
			for (SeckillItem item : items) {
				String stockKey = RedisSeckillConstants.SECKILL_COUPON_STOCK + item.getId();
				String usersKey = RedisSeckillConstants.SECKILL_COUPON_USERS + item.getId();
				redisTemplate.delete(Arrays.asList(stockKey, usersKey));
			}

			// 将活动状态改为禁用
			activityMapper.update(null,
					new LambdaUpdateWrapper<SeckillActivity>()
							.eq(SeckillActivity::getId, activity.getId())
							.set(SeckillActivity::getStatus, 2)
			);
		}
	}
}




