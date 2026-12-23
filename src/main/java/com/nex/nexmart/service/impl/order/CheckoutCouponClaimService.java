package com.nex.nexmart.service.impl.order;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.PointsMallItemMapper;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.mapper.UserPointsMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.entity.checkinPoint.PointsMallItem;
import com.nex.nexmart.model.entity.checkinPoint.UserPoints;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import com.nex.nexmart.model.entity.seckill.SeckillItem;
import com.nex.nexmart.service.intf.coupon.CouponService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 结算用券助手：查询当前真实可领取的秒杀、积分商城订单券。
 */
@Service
@RequiredArgsConstructor
public class CheckoutCouponClaimService {
	private final CouponService couponService;
	private final SeckillActivityMapper seckillActivityMapper;
	private final SeckillItemMapper seckillItemMapper;
	private final PointsMallItemMapper pointsMallItemMapper;
	private final CouponUserMapper couponUserMapper;
	private final UserPointsMapper userPointsMapper;

	@Transactional(readOnly = true)
	public ClaimableOrderCoupons load(Long userId) {
		LocalDateTime now = LocalDateTime.now();
		return new ClaimableOrderCoupons(loadSeckillCoupons(userId, now), loadPointsCoupons(userId, now));
	}

	private List<SeckillCoupon> loadSeckillCoupons(Long userId, LocalDateTime now) {
		List<SeckillActivity> activities = seckillActivityMapper.selectList(new LambdaQueryWrapper<SeckillActivity>()
				.eq(SeckillActivity::getStatus, 1)
				.eq(SeckillActivity::getActivityType, 2)
				.le(SeckillActivity::getStartTime, now)
				.ge(SeckillActivity::getEndTime, now));
		if (activities.isEmpty()) return List.of();

		Map<Long, String> activityNames = new HashMap<>();
		for (SeckillActivity activity : activities) activityNames.put(activity.getId(), activity.getName());
		List<Long> activityIds = activities.stream().map(SeckillActivity::getId).toList();
		List<SeckillItem> items = seckillItemMapper.selectList(new LambdaQueryWrapper<SeckillItem>()
				.eq(SeckillItem::getItemType, 2)
				.eq(SeckillItem::getStatus, 1)
				.in(SeckillItem::getActivityId, activityIds));
		if (items.isEmpty()) return List.of();

		Map<Long, Coupon> couponMap = loadCoupons(items.stream().map(SeckillItem::getCouponId)
				.filter(Objects::nonNull).distinct().toList());
		Map<Long, Long> counts = receivedCounts(userId, couponMap.keySet());
		Map<Long, SeckillCoupon> result = new LinkedHashMap<>();
		for (SeckillItem item : items) {
			Coupon coupon = couponMap.get(item.getCouponId());
			if (!isClaimableOrderCoupon(coupon, counts, now)) continue;
			SeckillCoupon candidate = new SeckillCoupon(coupon, item.getActivityId(),
					activityNames.get(item.getActivityId()), item.getId());
			result.merge(candidate.coupon().getId(), candidate, CheckoutCouponClaimService::preferSeckill);
		}
		return List.copyOf(result.values());
	}

	private static SeckillCoupon preferSeckill(SeckillCoupon left, SeckillCoupon right) {
		if (left.activityId() == null) return right;
		if (right.activityId() == null) return left;
		return left.activityId() <= right.activityId() ? left : right;
	}

	private List<PointsCoupon> loadPointsCoupons(Long userId, LocalDateTime now) {
		List<PointsMallItem> items = pointsMallItemMapper.selectList(new LambdaQueryWrapper<PointsMallItem>()
				.eq(PointsMallItem::getStatus, 1));
		if (items.isEmpty()) return List.of();

		Map<Long, Coupon> couponMap = loadCoupons(items.stream().map(PointsMallItem::getCouponId)
				.filter(Objects::nonNull).distinct().toList());
		Map<Long, Long> counts = receivedCounts(userId, couponMap.keySet());
		UserPoints points = userPointsMapper.selectOne(new LambdaQueryWrapper<UserPoints>()
				.eq(UserPoints::getUserId, userId));
		int balance = points == null || points.getTotalPoints() == null ? 0 : points.getTotalPoints();
		Map<Long, PointsCoupon> result = new LinkedHashMap<>();
		for (PointsMallItem item : items) {
			Coupon coupon = couponMap.get(item.getCouponId());
			if (item.getPointsCost() == null || item.getPointsCost() > balance) continue;
			if (!isClaimableOrderCoupon(coupon, counts, now)) continue;
			PointsCoupon candidate = new PointsCoupon(coupon, item.getId(), item.getPointsCost());
			result.merge(candidate.coupon().getId(), candidate, CheckoutCouponClaimService::preferPoints);
		}
		return List.copyOf(result.values());
	}

	private static PointsCoupon preferPoints(PointsCoupon left, PointsCoupon right) {
		if (left.pointsCost() == null) return right;
		if (right.pointsCost() == null) return left;
		return left.pointsCost() <= right.pointsCost() ? left : right;
	}

	private Map<Long, Coupon> loadCoupons(List<Long> couponIds) {
		if (couponIds.isEmpty()) return Map.of();
		Map<Long, Coupon> result = new HashMap<>();
		for (Coupon coupon : couponService.listByIds(couponIds)) result.put(coupon.getId(), coupon);
		return result;
	}

	private Map<Long, Long> receivedCounts(Long userId, Iterable<Long> couponIds) {
		List<Long> ids = new java.util.ArrayList<>();
		for (Long id : couponIds) ids.add(id);
		if (ids.isEmpty()) return Map.of();
		Map<Long, Long> counts = new HashMap<>();
		for (Map<String, Object> row : couponUserMapper.countByUserAndCoupons(userId, ids)) {
			Object idValue = row.get("coupon_id");
			Object countValue = row.get("cnt");
			if (idValue instanceof Number id && countValue instanceof Number count) {
				counts.put(id.longValue(), count.longValue());
			}
		}
		return counts;
	}

	private static boolean isClaimableOrderCoupon(Coupon coupon, Map<Long, Long> counts, LocalDateTime now) {
		if (coupon == null || !Objects.equals(coupon.getCouponType(), 2)
				|| !Objects.equals(coupon.getStatus(), 1)) return false;
		if (coupon.getValidDays() == null || coupon.getValidDays() <= 0) return false;
		if (coupon.getReceiveStart() != null && now.isBefore(coupon.getReceiveStart())) return false;
		if (coupon.getReceiveEnd() != null && now.isAfter(coupon.getReceiveEnd())) return false;
		if (coupon.getTotal() != null && coupon.getTotal() != -1
				&& (coupon.getRemained() == null || coupon.getRemained() <= 0)) return false;
		if (coupon.getPerLimit() != null && counts.getOrDefault(coupon.getId(), 0L) >= coupon.getPerLimit()) return false;
		return true;
	}

	public record ClaimableOrderCoupons(List<SeckillCoupon> seckill, List<PointsCoupon> points) {
		public static ClaimableOrderCoupons empty() {
			return new ClaimableOrderCoupons(List.of(), List.of());
		}
	}

	public record SeckillCoupon(Coupon coupon, Long activityId, String activityName, Long seckillItemId) {}
	public record PointsCoupon(Coupon coupon, Long pointsMallItemId, Integer pointsCost) {}
}