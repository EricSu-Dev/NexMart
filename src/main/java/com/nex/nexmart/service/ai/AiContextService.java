package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.common.constant.OrderStatusConstants;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.mapper.OrderMapper;
import com.nex.nexmart.mapper.UserPointsMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.ProductSpecMapper;
import com.nex.nexmart.mapper.base.PromotionMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.checkinPoint.UserPoints;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import com.nex.nexmart.model.vo.coupon.MyCouponVO;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.AddressService;
import com.nex.nexmart.service.intf.coupon.CouponUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class AiContextService {

	private static final int MAX_PRODUCT_DESCRIPTION_LENGTH = 600;
	private static final int MAX_PRODUCT_SPECS = 12;
	private static final int MAX_ORDER_ITEMS = 12;
	private static final Pattern DELIVERY_ADDRESS_QUESTION = Pattern.compile(
			"(?:收货|配送|邮寄|寄送|送货|订单)地址|(?:送|寄|发|配送)到(?:哪|什么地方)|地址(?:是)?(?:哪|什么)");
	private static final Pattern OTHER_ADDRESS_QUESTION = Pattern.compile("(?:退货|退回|寄回|商家|门店|仓库|自提|发货)(?:的)?地址");
	private static final Map<Integer, String> ORDER_STATUS = Map.of(
			OrderStatusConstants.CANCELLED, "已取消", OrderStatusConstants.PENDING_PAYMENT, "待付款",
			OrderStatusConstants.PENDING_DELIVERY, "待发货", OrderStatusConstants.PENDING_RECEIPT, "待收货",
			OrderStatusConstants.COMPLETED, "已完成");

	private final ProductMapper productMapper;
	private final ProductSpecMapper productSpecMapper;
	private final PromotionService promotionService;
	private final OrderMapper orderMapper;
	private final OrderItemMapper orderItemMapper;
	private final CouponUserService couponUserService;
	private final UserPointsMapper userPointsMapper;
	private final PromotionMapper promotionMapper;
	private final SeckillActivityMapper seckillActivityMapper;
	@Autowired
	private AddressService addressService;

	public String queryCurrentProduct(Long productId) {
		Product product = productMapper.selectById(productId);
		if (product == null || (!ProductStatusConstant.LISTED.equals(product.getStatus())
				&& !ProductStatusConstant.SOLD_OUT.equals(product.getStatus()))) {
			return "【当前咨询商品】商品不存在或已下架，无法提供其详情。";
		}
		List<ProductSpec> specs = !Integer.valueOf(1).equals(product.getHasSpec()) ? List.of()
				: productSpecMapper.selectList(new LambdaQueryWrapper<ProductSpec>()
						.select(ProductSpec::getSpecName, ProductSpec::getStock)
						.eq(ProductSpec::getProductId, productId)
						.orderByAsc(ProductSpec::getSort, ProductSpec::getId));
		Promotion promotion = null;
		BigDecimal discountedPrice = null;
		boolean promotionUnavailable = false;
		if (product.getPrice() != null) {
			try {
				promotion = promotionService.getActivePromotion(productId, product.getCategoryId(), product.getPrice());
				discountedPrice = promotion == null ? null
						: promotionService.calcDiscountedPrice(product.getPrice(), promotion);
			} catch (RuntimeException e) {
				promotionUnavailable = true;
				log.warn("AI 当前商品促销查询失败: {}", e.getClass().getSimpleName());
			}
		}
		return formatCurrentProduct(product, specs, discountedPrice, promotion, promotionUnavailable);
	}

	static String formatCurrentProduct(Product product, List<ProductSpec> specs, BigDecimal discountedPrice) {
		return formatCurrentProduct(product, specs, discountedPrice, null, false);
	}

	static String formatCurrentProduct(Product product, List<ProductSpec> specs, BigDecimal discountedPrice,
	                                    Promotion promotion) {
		return formatCurrentProduct(product, specs, discountedPrice, promotion, false);
	}

	static String formatCurrentProduct(Product product, List<ProductSpec> specs, BigDecimal discountedPrice,
	                                    Promotion promotion, boolean promotionUnavailable) {
		StringBuilder context = new StringBuilder("【当前咨询商品】\n商品名称：").append(product.getName());
		if (product.getPrice() != null) {
			context.append("\n标价：").append(product.getPrice().toPlainString()).append(" 元");
		}
		if (discountedPrice != null) {
			context.append("\n当前促销价：").append(discountedPrice.toPlainString()).append(" 元");
		}
		if (promotionUnavailable) {
			context.append("\n适用促销：暂时无法核实当前促销活动，请稍后查看商品详情（优惠券以个人券包和结算页为准）");
		} else if (promotion != null) {
			context.append("\n适用促销：").append(formatPromotion(promotion));
		} else {
			context.append("\n适用促销：暂无适用于当前商品的进行中促销活动（优惠券以个人券包和结算页为准）");
		}
		if (ProductStatusConstant.SOLD_OUT.equals(product.getStatus())) {
			context.append("\n销售状态：已售空");
		} else if (Integer.valueOf(1).equals(product.getHasSpec())) {
			appendProductSpecs(context, specs);
		} else if (product.getStock() != null) {
			context.append("\n当前库存：").append(product.getStock()).append(" 件");
		}
		if (StringUtils.hasText(product.getDescription())) {
			String description = product.getDescription().strip();
			int length = description.codePointCount(0, description.length());
			int end = description.offsetByCodePoints(0, Math.min(MAX_PRODUCT_DESCRIPTION_LENGTH, length));
			context.append("\n商品介绍：").append(description, 0, end);
		}
		return context.toString();
	}

	static String formatPromotion(Promotion promotion) {
		String name = StringUtils.hasText(promotion.getName()) ? promotion.getName().strip() : "当前促销活动";
		List<String> details = new ArrayList<>();
		boolean threshold = promotion.getMinAmount() != null && promotion.getMinAmount().signum() > 0;
		if (Integer.valueOf(1).equals(promotion.getType())) {
			if (threshold && promotion.getDiscountAmount() != null) {
				details.add("满 " + money(promotion.getMinAmount()) + " 元减 " + money(promotion.getDiscountAmount()) + " 元");
			} else if (promotion.getDiscountAmount() != null) {
				details.add("减 " + money(promotion.getDiscountAmount()) + " 元");
			}
		} else if (Integer.valueOf(2).equals(promotion.getType()) && promotion.getDiscountRate() != null) {
			details.add((threshold ? "满 " + money(promotion.getMinAmount()) + " 元享 " : "")
					+ money(promotion.getDiscountRate().multiply(BigDecimal.TEN)) + " 折");
		}
		if (promotion.getEndTime() != null) {
			details.add("有效期至 " + promotion.getEndTime().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")));
		}
		return details.isEmpty() ? name : name + "（" + String.join("，", details) + "）";
	}

	private static void appendProductSpecs(StringBuilder context, List<ProductSpec> specs) {
		if (specs.isEmpty()) {
			context.append("\n规格库存：暂无可用数据");
			return;
		}
		if (specs.stream().allMatch(spec -> spec.getStock() != null)) {
			long total = specs.stream().mapToLong(ProductSpec::getStock).sum();
			context.append("\n规格总库存：").append(total).append(" 件");
		}
		context.append("\n规格库存：");
		for (ProductSpec spec : specs.stream().limit(MAX_PRODUCT_SPECS).toList()) {
			context.append("\n- ").append(spec.getSpecName()).append("：");
			context.append(spec.getStock() == null ? "未提供" : spec.getStock() + " 件");
		}
		if (specs.size() > MAX_PRODUCT_SPECS) context.append("\n其余规格请在商品详情页查看。");
	}


	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public String queryProduct(String keyword) {
		if (keyword == null || keyword.isBlank()) {
			return "请提供商品名称或型号，以便查询实时价格和库存。";
		}
		var search = new ProductMapper.PromotionPriceSearch(keyword.strip(), null, null, null,
				null, false, false, LocalDateTime.now(), true);
		var page = productMapper.pageByPromotionPrice(search, 1, 5);
		var products = page.getRecords();
		if (products.isEmpty()) return "商城中未找到与\"" + keyword + "\"相关的商品";
		var reply = new StringBuilder(page.getTotal() == 1 ? "找到以下商品：" : "找到 " + page.getTotal() + " 件相关商品，请核对商品名称：");
		for (var product : products) {
			reply.append("\n- ").append(product.getName()).append("，标价 ").append(product.getPrice().toPlainString()).append(" 元");
			if (product.getDiscountedPrice() != null) {
				reply.append("，当前活动价 ").append(product.getDiscountedPrice().toPlainString()).append(" 元");
			}
			if (product.getStock() != null) reply.append("，库存 ").append(product.getStock()).append(" 件");
		}
		return reply.append("\n券后价以本人可用优惠券及结算预览为准。").toString();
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

	public String queryOrders(Long userId, List<Integer> statuses, String mode) {
		if (statuses != null && (statuses.isEmpty() || statuses.stream().anyMatch(s -> s == null || s < 0 || s > 4)))
			throw new IllegalArgumentException("invalid order statuses");
		long count = countOrders(userId, statuses);
		StringBuilder result = new StringBuilder("符合条件的订单共 ").append(count).append(" 笔。");
		if (statuses != null && statuses.size() == 2 && statuses.containsAll(List.of(
				OrderStatusConstants.PENDING_DELIVERY, OrderStatusConstants.PENDING_RECEIPT))) result.append("包含待发货和待收货订单。");
		if (!"count".equals(mode) && count > 0) {
			var query = new LambdaQueryWrapper<Order>().eq(Order::getUserId, userId)
					.in(statuses != null, Order::getStatus, statuses)
					.orderByDesc(Order::getCreatedAt, Order::getId).last("LIMIT 10");
			for (Order order : orderMapper.selectList(query)) result.append("\n- ").append(formatOrder(order));
			if (count > 10) result.append("\n仅列出最近 10 笔。");
		}
		return result.toString();
	}

	public String queryOrderCounts(Long userId, List<Integer> statuses) {
		List<Integer> selected = statuses == null ? ORDER_STATUS.keySet().stream().sorted().toList() : statuses;
		StringBuilder result = new StringBuilder();
		long total = 0;
		for (Integer status : selected) {
			if (!ORDER_STATUS.containsKey(status)) throw new IllegalArgumentException("invalid order status");
			long count = countOrders(userId, List.of(status));
			result.append(orderStatus(status)).append("：").append(count).append(" 笔\n");
			total += count;
		}
		return result.append("以上状态合计 ").append(total).append(" 笔。").toString();
	}

	private long countOrders(Long userId, List<Integer> statuses) {
		return orderMapper.selectCount(new LambdaQueryWrapper<Order>().eq(Order::getUserId, userId)
				.in(statuses != null, Order::getStatus, statuses));
	}

	private String formatOrder(Order order) {
		String amount = order.getFinalAmount() == null ? "" : "，下单时应付" + order.getFinalAmount().toPlainString() + "元";
		return "订单号" + order.getOrderNo() + "，订单状态：" + orderStatus(order.getStatus())
				+ "，支付状态：" + paymentStatus(order.getPayStatus()) + amount;
	}

	Order findCurrentOrder(Long userId, Long orderId, boolean addressOnly) {
		return findOrder(userId, orderId, null, addressOnly);
	}

	Order findOrder(Long userId, Long orderId, String orderNo, boolean addressOnly) {
		var query = new LambdaQueryWrapper<Order>()
				.eq(Order::getUserId, userId)
				.eq(orderNo != null, Order::getOrderNo, orderNo)
				.eq(orderNo == null, Order::getId, orderId);
		if (addressOnly) {
			query.select(Order::getId, Order::getAddress);
		} else {
			query.select(Order::getId, Order::getOrderNo, Order::getStatus, Order::getPayStatus,
					Order::getOriginalAmount, Order::getFinalAmount, Order::getPromotionTotalDiscount,
					Order::getSeckillDiscount, Order::getProductCouponTotalDiscount, Order::getOrderCouponName,
					Order::getOrderCouponDiscount);
		}
		return orderMapper.selectOne(query);
	}

	String describeCurrentOrder(Order ownedOrder) {
		String facts = formatCurrentOrder(ownedOrder);
		try {
			List<OrderItem> items = orderItemMapper.selectList(new LambdaQueryWrapper<OrderItem>()
					.select(OrderItem::getProductName, OrderItem::getSpecName, OrderItem::getQuantity,
							OrderItem::getPrice, OrderItem::getCouponName, OrderItem::getCouponDiscount)
					.eq(OrderItem::getOrderId, ownedOrder.getId())
					.orderByAsc(OrderItem::getId)
					.last("LIMIT " + (MAX_ORDER_ITEMS + 1)));
			return facts + formatOrderItems(items);
		} catch (RuntimeException error) {
			log.warn("AI 订单商品明细查询失败：{}", error.getClass().getSimpleName());
			return facts + "\n订单商品明细暂不可用。";
		}
	}

	static boolean isDeliveryAddressQuestion(String message) {
		String compactMessage = message.replaceAll("[\\s\\p{Z}]", "");
		return DELIVERY_ADDRESS_QUESTION.matcher(compactMessage).find()
				&& !OTHER_ADDRESS_QUESTION.matcher(compactMessage).find();
	}

	static String formatDeliveryAddress(Order order) {
		return StringUtils.hasText(order.getAddress())
				? "这笔订单的收货地址是：" + order.getAddress() + "。如需修改，请联系人工客服核实。"
				: "这笔订单暂无收货地址记录，可以打开订单详情核对。";
	}

	String defaultDeliveryAddress(Long userId) {
		return addressService.listByUserId(userId).stream()
				.filter(address -> Integer.valueOf(1).equals(address.getIsDefault()))
				.findFirst()
				.filter(address -> StringUtils.hasText(address.getDetailAddress()))
				.map(address -> Stream.of(address.getProvince(), address.getCity(),
								address.getDistrict(), address.getDetailAddress())
						.filter(StringUtils::hasText).collect(Collectors.joining()))
				.orElse(null);
	}

	static String formatCurrentOrder(Order order) {
		StringBuilder facts = new StringBuilder("【当前咨询订单】");
		if (StringUtils.hasText(order.getOrderNo())) facts.append("\n订单号：").append(order.getOrderNo());
		facts.append("\n订单状态：").append(orderStatus(order.getStatus()))
				.append("\n支付状态：").append(paymentStatus(order.getPayStatus()));
		if (order.getOriginalAmount() != null) {
			facts.append("\n商品原价合计：").append(order.getOriginalAmount().toPlainString()).append(" 元");
		}
		if (order.getFinalAmount() != null) {
			facts.append("\n下单时应付金额：").append(order.getFinalAmount().toPlainString()).append(" 元");
		}
		appendDiscount(facts, "活动优惠", order.getPromotionTotalDiscount());
		appendDiscount(facts, "秒杀优惠", order.getSeckillDiscount());
		appendDiscount(facts, "商品券优惠", order.getProductCouponTotalDiscount());
		String orderCouponLabel = StringUtils.hasText(order.getOrderCouponName())
				? "订单券优惠（" + order.getOrderCouponName() + "）" : "订单券优惠";
		appendDiscount(facts, orderCouponLabel, order.getOrderCouponDiscount());
		facts.append("\n下一步可做：").append(orderNextStep(order.getStatus()));
		return facts.toString();
	}

	private static String orderNextStep(Integer status) {
		if (status == null) return "可打开「我的订单」查看订单详情；如需帮助请联系人工客服。";
		return switch (status) {
			case OrderStatusConstants.CANCELLED ->
					"可在「我的订单」查看记录，或选择「再次购买」重新加入购物车；再次购买前请核对规格、库存和当前价格。";
			case OrderStatusConstants.PENDING_PAYMENT ->
					"可前往「我的订单」→「待付款」继续支付，或主动取消订单；下单 15 分钟未付款会自动取消。";
			case OrderStatusConstants.PENDING_DELIVERY ->
					"等待商家处理发货，可在「我的订单」查看详情；如对发货有疑问，可联系人工客服。";
			case OrderStatusConstants.PENDING_RECEIPT ->
					"收到商品并核对无误后，可在「我的订单」→「待收货」点击「确认收货」；尚未收到商品请先核对订单信息或联系人工客服。";
			case OrderStatusConstants.COMPLETED ->
					"未评价的商品可在「我的订单」评价；订单完成后 7 天内且未申请过该商品售后、有可退金额时可申请退货退款；也可选择「再次购买」，再次购买前请核对规格、库存和当前价格。";
			default -> "可打开「我的订单」查看订单详情；如需帮助请联系人工客服。";
		};
	}

	private static void appendDiscount(StringBuilder facts, String label, BigDecimal discount) {
		if (discount != null && discount.signum() > 0) {
			facts.append("\n").append(label).append("：").append(discount.toPlainString()).append(" 元");
		}
	}

	private static String formatOrderItems(List<OrderItem> items) {
		if (items.isEmpty()) return "\n订单暂无商品明细。";
		StringBuilder facts = new StringBuilder("\n订单商品清单（下单时记录）：");
		for (OrderItem item : items.stream().limit(MAX_ORDER_ITEMS).toList()) {
			facts.append("\n- ").append(item.getProductName());
			if (StringUtils.hasText(item.getSpecName())) facts.append(" · ").append(item.getSpecName());
			if (item.getQuantity() != null) facts.append("，数量 ").append(item.getQuantity());
			if (item.getPrice() != null) facts.append("，下单时原单价 ").append(item.getPrice().toPlainString()).append(" 元");
			if (item.getCouponDiscount() != null && item.getCouponDiscount().signum() > 0) {
				facts.append("，商品券");
				if (StringUtils.hasText(item.getCouponName())) facts.append("「").append(item.getCouponName()).append("」");
				facts.append("优惠 ").append(item.getCouponDiscount().toPlainString()).append(" 元");
			}
		}
		if (items.size() > MAX_ORDER_ITEMS) facts.append("\n只显示前 ").append(MAX_ORDER_ITEMS).append(" 个订单项。");
		return facts.toString();
	}

	private static String paymentStatus(Integer status) {
		if (Integer.valueOf(1).equals(status)) return "已支付";
		if (Integer.valueOf(0).equals(status)) return "未支付";
		return "未知";
	}

	private static String orderStatus(Integer status) {
		return status == null ? "未知" : ORDER_STATUS.getOrDefault(status, "未知");
	}

	public String queryCoupon(Long userId, boolean expiresThisWeek) {
		LocalDateTime now = LocalDateTime.now();
		return describeCoupons(couponUserService.getMyCoupons(userId, 0, null), expiresThisWeek, now);
	}

	static String describeCoupons(List<MyCouponVO> coupons, boolean expiresThisWeek, LocalDateTime now) {
		LocalDateTime nextMonday = now.toLocalDate().with(TemporalAdjusters.next(DayOfWeek.MONDAY)).atStartOfDay();
		List<MyCouponVO> matching = coupons.stream()
				.filter(coupon -> coupon.getExpireAt() != null && coupon.getExpireAt().isAfter(now))
				.filter(coupon -> !expiresThisWeek || coupon.getExpireAt().isBefore(nextMonday))
				.sorted(Comparator.comparing(MyCouponVO::getExpireAt))
				.toList();
		String period = expiresThisWeek ? "本周到期的" : "当前";
		if (matching.isEmpty()) return "你" + period + "已领未用且有效的优惠券为 0 张。";

		int limit = 8;
		DateTimeFormatter expirationFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
		StringBuilder details = new StringBuilder("你").append(period).append("已领未用且有效的优惠券有 ")
				.append(matching.size()).append(" 张。");
		for (MyCouponVO coupon : matching.stream().limit(limit).toList()) {
			String scope = Integer.valueOf(2).equals(coupon.getCouponType()) ? "订单券" : coupon.getScopeDesc();
			if (StringUtils.hasText(scope) && StringUtils.hasText(coupon.getScopeName())) {
				scope += "「" + coupon.getScopeName() + "」";
			}
			BigDecimal minimum = coupon.getMinAmount();
			String threshold = minimum != null && minimum.signum() > 0
					? "满 " + money(minimum) + " 元可用" : "无金额门槛";
			details.append("\n- ").append(coupon.getName()).append(" · ").append(couponDiscount(coupon))
					.append(" · ").append(threshold).append(" · ").append(StringUtils.hasText(scope) ? scope : "适用范围待核实")
					.append(" · ").append(coupon.getExpireAt().format(expirationFormat)).append(" 到期");
		}
		if (matching.size() > limit) details.append("\n已列出最先到期的 ").append(limit).append(" 张，其余可在「我的券包」查看。");
		return details.append("\n具体商品和订单能否使用，以结算页校验为准。").toString();
	}

	private static String couponDiscount(MyCouponVO coupon) {
		if (Integer.valueOf(2).equals(coupon.getDiscountType())) {
			return coupon.getDiscountRate() == null ? "折扣优惠" : money(coupon.getDiscountRate().multiply(BigDecimal.TEN)) + " 折";
		}
		return coupon.getDiscountAmount() == null ? "优惠金额待核实" : "减 " + money(coupon.getDiscountAmount()) + " 元";
	}

	private static String money(BigDecimal amount) {
		return amount.stripTrailingZeros().toPlainString();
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
