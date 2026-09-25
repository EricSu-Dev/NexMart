package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.UserPointsMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.PromotionMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.checkinPoint.UserPoints;
import com.nex.nexmart.model.entity.coupon.CouponUser;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class AiContextService {

	private final ProductMapper productMapper;
	private final OrderMapper orderMapper;
	private final CouponUserMapper couponUserMapper;
	private final UserPointsMapper userPointsMapper;
	private final PromotionMapper promotionMapper;
	private final SeckillActivityMapper seckillActivityMapper;


	// 商品查询（按关键词，最多5条）
	public String queryProduct(String keyword) {
		if (keyword == null || keyword.isBlank()) {
			return "请提供商品名称或型号，以便查询实时价格和库存。";
		}
		String[] keywords = keyword.split("\\s+");
		List<Product> products = productMapper.selectList(
				new LambdaQueryWrapper<Product>()
						.and(w -> {
							for (String kw : keywords) {
								w.or(inner -> inner
										.like(Product::getName, kw)
										.or()
										.like(Product::getDescription, kw));
							}
						})
						.eq(Product::getStatus, 1)
						.last("limit 5")
		);
		if (products.isEmpty()) return "商城中未找到与\"" + keyword + "\"相关的商品";
		StringBuilder sb = new StringBuilder("以下是相关商品：\n");
		for (Product p : products) {
			sb.append(String.format("- %s，售价%.2f元，库存%d件\n",
					p.getName(), p.getPrice(), p.getStock()));
		}
		return sb.toString();
	}

	// 进行中的促销活动
	public String queryPromotion() {
		LocalDateTime now = LocalDateTime.now();
		List<Promotion> list = promotionMapper.selectList(
				new LambdaQueryWrapper<Promotion>()
						.eq(Promotion::getStatus, 1)
						.le(Promotion::getStartTime, now)
						.ge(Promotion::getEndTime, now)
		);
		if (list.isEmpty()) return "当前没有进行中的促销活动。";
		StringBuilder sb = new StringBuilder("当前进行中的促销活动：\n");
		for (Promotion p : list) {
			String discount = p.getType() == 1
					? String.format("满%.0f减%.0f", p.getMinAmount(), p.getDiscountAmount())
					: String.format("%.0f折", p.getDiscountRate().multiply(BigDecimal.TEN));
			sb.append(String.format("- %s：%s，有效期至%s\n",
					p.getName(), discount,
					p.getEndTime().format(DateTimeFormatter.ofPattern("MM月dd日HH时"))));
		}
		return sb.toString();
	}

	// 进行中的秒杀活动
	public String querySeckill() {
		LocalDateTime now = LocalDateTime.now();
		List<SeckillActivity> list = seckillActivityMapper.selectList(
				new LambdaQueryWrapper<SeckillActivity>()
						.eq(SeckillActivity::getStatus, 1)
						.le(SeckillActivity::getStartTime, now)
						.ge(SeckillActivity::getEndTime, now)
		);
		if (list.isEmpty()) return "当前没有进行中的秒杀活动。";
		StringBuilder sb = new StringBuilder("当前进行中的秒杀活动:\n");
		for (SeckillActivity a : list) {
			sb.append(String.format("- %s,截止%s\n",
					a.getName(),
					a.getEndTime().format(DateTimeFormatter.ofPattern("yyyy年MM月dd日HH时"))));
		}
		return sb.toString();
	}

	// 用户最近10条订单
	public String queryOrder(Long userId, String orderNo) {
		if (orderNo != null && !orderNo.isBlank()) {
			Order order = orderMapper.selectOne(new LambdaQueryWrapper<Order>()
					.eq(Order::getUserId, userId)
					.eq(Order::getOrderNo, orderNo));
			if (order == null) return "未找到该订单号对应的本人订单，请核对订单号。";
			return "您的订单：" + formatOrder(order);
		}
		List<Order> orders = orderMapper.selectList(
				new LambdaQueryWrapper<Order>()
						.eq(Order::getUserId, userId)
						.orderByDesc(Order::getCreatedAt)
						.last("limit 10")
		);
		if (orders.isEmpty()) return "您暂时还没有订单。";
		StringBuilder sb = new StringBuilder("您最近的订单：\n");
		for (Order o : orders) sb.append("- ").append(formatOrder(o)).append('\n');
		return sb.toString();
	}

	private String formatOrder(Order order) {
		Map<Integer, String> statusMap = Map.of(
				0, "已取消", 1, "待付款", 2, "待发货", 3, "待收货", 4, "已完成");
		return String.format("订单号%s，实付%.2f元，状态：%s",
				order.getOrderNo(), order.getFinalAmount(),
				statusMap.getOrDefault(order.getStatus(), "未知"));
	}

	// 用户未使用的优惠券
	public String queryCoupon(Long userId) {
		List<CouponUser> list = couponUserMapper.selectList(
				new LambdaQueryWrapper<CouponUser>()
						.eq(CouponUser::getUserId, userId)
						.eq(CouponUser::getStatus, 0)
						.ge(CouponUser::getExpireAt, LocalDateTime.now())
		);
		if (list.isEmpty()) return "您当前没有可用的优惠券。";
		return String.format("您当前有%d张可用优惠券，请前往\"个人中心\"的\"我的券包\"查看详情", list.size());
	}

	// 用户积分
	public String queryPoints(Long userId) {
		UserPoints up = userPointsMapper.selectOne(
				new LambdaQueryWrapper<UserPoints>().eq(UserPoints::getUserId, userId)
		);
		if (up == null) return "您当前积分为0,可前往首页的\"签到领积分\"去领取积分";
		return String.format("您当前积分余额为%d分，可前往积分商城兑换优惠券。", up.getTotalPoints());
	}

}
