package com.nex.nexmart.service.impl.checkinPoint;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nex.nexmart.common.constant.PointsChangeTypeConstant;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.UserPointsMapper;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.model.dto.PointsMallItemDTO;
import com.nex.nexmart.model.entity.checkinPoint.PointsMallItem;
import com.nex.nexmart.model.entity.checkinPoint.UserPoints;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.coupon.CouponUser;
import com.nex.nexmart.model.vo.ExchangeResultVO;
import com.nex.nexmart.model.vo.checkinPoint.PointsMallItemVO;
import com.nex.nexmart.model.vo.checkinPoint.PointsMallVO;
import com.nex.nexmart.model.vo.checkinPoint.PointsRedemptionVO;
import com.nex.nexmart.service.intf.PointsMallItemService;
import com.nex.nexmart.mapper.PointsMallItemMapper;
import com.nex.nexmart.service.intf.checkinPoint.UserPointsService;
import com.nex.nexmart.service.intf.coupon.CouponService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
* @author Eric
*  针对表【points_mall_item(积分商城兑换项表)】的数据库操作Service实现
*  2026-04-12 13:44:58
*/
@Service
@RequiredArgsConstructor
public class PointsMallItemServiceImpl extends ServiceImpl<PointsMallItemMapper, PointsMallItem>
		implements PointsMallItemService {

	private final CouponService couponService;
	private final CouponUserMapper couponUserMapper;
	private final UserPointsService userPointsService;
	private final UserPointsMapper userPointsMapper;

	@Override
	@Transactional
	public void createItem(PointsMallItemDTO dto) {
		// 校验券存在且是订单券
		Coupon coupon = couponService.getById(dto.getCouponId());
		if (coupon == null) {
			throw new BusinessException("券不存在");
		}
		if (coupon.getCouponType() != 2) {
			throw new BusinessException("积分商城只支持订单券");
		}
		if(coupon.getReceiveChannel()!=null) {
			throw new BusinessException("当前订单券已存在领取渠道");
		}
		PointsMallItem item = new PointsMallItem();
		item.setCouponId(dto.getCouponId());
		item.setPointsCost(dto.getPointsCost());
		item.setStatus(1);
		save(item);
		couponService.lambdaUpdate()
				.eq(Coupon::getId, dto.getCouponId())
				.set(Coupon::getReceiveChannel,2)//领取渠道为积分商城
				.update();
	}

	@Override
	public void updateStatus(Long id, Integer status) {
		PointsMallItem item = getById(id);
		if (item == null) {
			throw new BusinessException("兑换项不存在");
		}
		lambdaUpdate()
				.eq(PointsMallItem::getId, id)
				.set(PointsMallItem::getStatus, status)
				.update();
	}

	@Override
	public List<PointsMallItemVO> listItems(String keyword, Integer discountType, Integer status) {
		return baseMapper.selectItemsWithCoupon(keyword, discountType, status);
	}

	@Override
	public void updatePointsCost(Long id, Integer pointsCost) {
		PointsMallItem item = getById(id);
		if (item == null) {
			throw new BusinessException("兑换项不存在");
		}
		if (item.getStatus() == 1) {
			throw new BusinessException("请先下架后再修改");
		}
		lambdaUpdate()
				.eq(PointsMallItem::getId, id)
				.set(PointsMallItem::getPointsCost, pointsCost)
				.update();
	}

	@Override
	@Transactional
	public void deleteItem(Long id) {
		PointsMallItem item = getById(id);
		if (item == null) {
			throw new BusinessException("兑换项不存在");
		}
		if (item.getStatus() == 1) {
			throw new BusinessException("请先下架后再删除");
		}
		removeById(id);
		//清除领取渠道
		couponService.lambdaUpdate()
				.eq(Coupon::getId, item.getCouponId())
				.set(Coupon::getReceiveChannel,null)
				.update();
	}

	@Override
	@Transactional(readOnly = true)
	public PointsMallVO getUserMall(Long userId) {
		return loadMall(userId).mall();
	}

	@Override
	@Transactional(readOnly = true)
	public PointsRedemptionVO getRedemptionOptions(Long userId) {
		MallSnapshot snapshot = loadMall(userId);
		return new PointsRedemptionVO(snapshot.mall().getTotalPoints(), snapshot.options());
	}

	private MallSnapshot loadMall(Long userId) {
		LocalDateTime now = LocalDateTime.now();
		List<PointsMallItemVO> items = baseMapper.selectItemsWithCoupon(null, null, 1).stream()
				.filter(item -> item.getReceiveEnd() == null || !now.isAfter(item.getReceiveEnd()))
				.toList();
		UserPoints userPoints = userPointsService.lambdaQuery().eq(UserPoints::getUserId, userId).one();
		int balance = userPoints == null ? 0 : userPoints.getTotalPoints();
		PointsMallVO mall = new PointsMallVO();
		mall.setTotalPoints(balance);
		mall.setItems(items);

		List<Long> couponIds = items.stream()
				.map(PointsMallItemVO::getCouponId).filter(Objects::nonNull).distinct().toList();
		Map<Long, Coupon> coupons = couponIds.isEmpty() ? Map.of() : couponService.listByIds(couponIds).stream()
				.collect(Collectors.toMap(Coupon::getId, Function.identity()));
		Map<Long, Long> receivedCounts = new HashMap<>();
		if (!couponIds.isEmpty()) {
			for (var row : couponUserMapper.countByUserAndCoupons(userId, couponIds)) {
				receivedCounts.put(((Number) row.get("coupon_id")).longValue(), ((Number) row.get("cnt")).longValue());
			}
		}

		List<PointsRedemptionVO.Option> options = new ArrayList<>();
		for (PointsMallItemVO item : items) {
			Coupon coupon = item.getCouponId() == null ? null : coupons.get(item.getCouponId());
			if (coupon == null) {
				item.setRedeemable(false);
				item.setRedemptionReason("已下架");
				continue;
			}
			var option = redemptionOption(item, coupon, balance,
					receivedCounts.getOrDefault(item.getCouponId(), 0L), now);
			item.setRedeemable(option.redeemable());
			String reason = option.couponBlocker();
			if (reason == null && !option.redeemable()) reason = "积分不足";
			item.setRedemptionReason(reason);
			options.add(option);
		}
		return new MallSnapshot(mall, options);
	}

	private record MallSnapshot(PointsMallVO mall, List<PointsRedemptionVO.Option> options) {}

	static PointsRedemptionVO.Option redemptionOption(PointsMallItemVO item, Coupon coupon, int balance,
	                                                   long received, LocalDateTime now) {
		String blocker = couponBlocker(coupon, now);
		if (blocker == null) blocker = limitBlocker(coupon, received);
		int missingPoints = Math.max(0, item.getPointsCost() - balance);
		return new PointsRedemptionVO.Option(item.getId(), coupon.getName(), coupon.getDiscountAmount(),
				coupon.getDiscountRate(), item.getPointsCost(), missingPoints, blocker == null && missingPoints == 0,
				blocker, coupon.getReceiveStart());
	}

	private static String couponBlocker(Coupon coupon, LocalDateTime now) {
		if (coupon == null || !Objects.equals(coupon.getStatus(), 1)) return "已下架";
		if (coupon.getReceiveStart() != null && now.isBefore(coupon.getReceiveStart())) return "尚未开始";
		if (coupon.getReceiveEnd() != null && now.isAfter(coupon.getReceiveEnd())) return "已结束";
		if (coupon.getTotal() != -1 && coupon.getRemained() <= 0) return "已抢光";
		return null;
	}

	private static String limitBlocker(Coupon coupon, long received) {
		return received >= coupon.getPerLimit() ? "已达领取上限" : null;
	}

	@Override
	@Transactional
	public ExchangeResultVO exchange(Long userId, Long itemId) {
		// 1. 校验兑换项
		PointsMallItem item = lambdaQuery().eq(PointsMallItem::getId, itemId).last("FOR UPDATE").one();
		if (item == null || item.getStatus() != 1) {
			throw new BusinessException("兑换项不存在或已下架");
		}

		// 先锁券，再读取领取次数，确保并发兑换按最新领取记录和券状态校验。
		Coupon coupon = couponService.lambdaQuery().eq(Coupon::getId, item.getCouponId()).last("FOR UPDATE").one();
		LocalDateTime now = LocalDateTime.now();
		String blocker = couponBlocker(coupon, now);
		if (blocker != null) throw new BusinessException(blocker);

		long received = couponUserMapper.countByUserAndCoupon(userId, item.getCouponId());
		blocker = limitBlocker(coupon, received);
		if (blocker != null) throw new BusinessException(blocker);

		// 6. 扣减积分（原子操作，UPDATE WHERE 兜底）
		int updated = userPointsMapper.deductPoints(userId, item.getPointsCost());
		if (updated == 0) {
			throw new BusinessException("积分不足");
		}

		// 7. 查最新余额
		UserPoints userPoints = userPointsService.lambdaQuery().eq(UserPoints::getUserId, userId).one();
		int remainPoints = userPoints.getTotalPoints();

		// 8. 写积分流水
		userPointsService.writeLog(userId, PointsChangeTypeConstant.EXCHANGE,
				-item.getPointsCost(), remainPoints,
				"兑换券：" + coupon.getName(), itemId);

		// 9. 扣减券库存
		// 10. 发券
		LocalDateTime expireAt = now.plusDays(coupon.getValidDays());
		if (coupon.getTotal() != -1) {
			boolean stockUpdated = couponService.lambdaUpdate()
					.eq(Coupon::getId, coupon.getId())
					.gt(Coupon::getRemained, 0)
					.setSql("remained = remained - 1")
					.update();
			if (!stockUpdated) {
				throw new BusinessException("已抢光");
			}
		}

		CouponUser couponUser = new CouponUser();
		couponUser.setUserId(userId);
		couponUser.setCouponId(coupon.getId());
		couponUser.setCouponType(2);
		couponUser.setStatus(0);
		couponUser.setReceivedAt(now);
		couponUser.setExpireAt(expireAt);
		couponUser.setCreatedAt(now);
		couponUser.setUpdatedAt(now);
		if (couponUserMapper.insert(couponUser) != 1) {
			throw new BusinessException("兑换失败，请重试");
		}

		// 11. 组装返回
		ExchangeResultVO vo = new ExchangeResultVO();
		vo.setPointsUsed(item.getPointsCost());
		vo.setRemainPoints(remainPoints);
		vo.setCouponName(coupon.getName());
		vo.setExpireAt(expireAt);
		return vo;
	}

}




