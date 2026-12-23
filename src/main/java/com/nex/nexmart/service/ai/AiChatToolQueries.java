package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.model.entity.ai.AiSession;
import com.nex.nexmart.model.entity.order.Order;
import com.nex.nexmart.service.ai.intent.AiIntentHandler;
import com.nex.nexmart.service.ai.intent.PointsMallIntentHandler;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.ToolCallback;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Adapts the existing read services to the tools offered for this chat turn. */
@Slf4j
final class AiChatToolQueries {
	private static final Pattern PRICE_QUESTION = Pattern.compile(
			"^(?:请问|(?:请|帮我)?(?:查(?:询)?|看)(?:一下|下)?)?\\h*"
					+ "([\\p{L}\\p{N}\\h【】()+.·_-]{0,100}?)\\h*(?:的)?(?:现在|目前|当前|最低)?"
					+ "(?:(?:卖|券后|到手)?(?:多少钱|多少元|几块钱|什么价)"
					+ "|(?:售价|标价|原价|活动价|促销价|券后价|到手价|价格)(?:(?:是)?(?:多少(?:元)?|几块钱|多少钱))?)"
					+ "(?:一[件个台])?(?:呢|啊)?[？?。！!]*$");
	private static final Pattern NON_PRODUCT_PRICE = Pattern.compile("订单|这单|这笔|退款|退货|运费|购物车|积分|分别|以及");
	private final AiToolTurn turn;
	private final AiContextService context;
	private final AiRefundContextService refunds;
	private final AiRefundEligibilityService eligibility;
	private final AiPersonalRecordService personalRecords;
	private final AiKnowledgeService knowledge;
	private final RagRetrievalService rag;
	private final AiChatPersistenceService persistence;
	private final Map<String, AiIntentHandler> handlers;
	private final Long userId;
	private final Long sessionId;
	private final Long productId;
	private final Long orderId;
	private final Long refundId;
	private final String question;
	private final String explicitOrderNo;
	private final Long explicitRefundId;
	private final String priceTarget;

	private boolean orderResolved;
	private Order ownedOrder;
	private final AtomicBoolean priceQueryStarted = new AtomicBoolean();
	private volatile String priceQuote;

	AiChatToolQueries(AiToolTurn turn, AiContextService context, AiRefundContextService refunds,
	                  AiRefundEligibilityService eligibility, AiPersonalRecordService personalRecords,
	                  AiKnowledgeService knowledge, RagRetrievalService rag,
	                  AiChatPersistenceService persistence, Map<String, AiIntentHandler> handlers,
	                  Long userId, Long sessionId, String question, Long productId, Long orderId, Long refundId,
	                  boolean categoriesHandled) {
		this.turn = turn;
		this.context = context;
		this.refunds = refunds;
		this.eligibility = eligibility;
		this.personalRecords = personalRecords;
		this.knowledge = knowledge;
		this.rag = rag;
		this.persistence = persistence;
		this.handlers = handlers;
		this.userId = userId;
		this.sessionId = sessionId;
		this.productId = productId;
		this.orderId = orderId;
		this.refundId = refundId;
		this.question = question;
		this.explicitOrderNo = AiIntentClassifier.explicitOrderNumber(question);
		this.explicitRefundId = AiIntentClassifier.explicitRefundId(question);
		String target = categoriesHandled ? null : priceTarget(question);
		this.priceTarget = "".equals(target) && (orderId != null || refundId != null) ? null : target;
	}

	List<ToolCallback> callbacks(boolean categoriesHandled) {
		ToolCallback product = turn.tool("product", "查询商品",
				"查在售商品、标价、当前活动价和库存。keyword 为搜索词，空值使用会话关联商品。券后价以结算预览为准。",
				Keyword.class, args -> product(args.keyword()));
		if (hasPriceQuestion()) return List.of(product);
		String today = LocalDate.now(AiPersonalRecordService.SHOP_ZONE).toString();
		var callbacks = List.of(
				product,
				simple("categories", "查询商品分类", "查商城公开商品分类。", "query_category"),
				turn.tool("order_detail", "查询订单详情", "查本人本轮明确提供的订单号或已选订单。不会提供收货地址。",
						NoArgs.class, args -> orderDetails()),
				turn.tool("order_stats", "查询订单统计", "查本人全量订单。mode 为 count（合计）、list（最近最多十笔及总数）、separate（指定状态分项及合计）。statuses: 0取消、1待付款、2待发货、3待收货、4完成。未收货用[2,3]；未限定状态时省略。此工具不能统计实际退款到账。",
						OrderStats.class, this::orderStats),
				turn.tool("refund_eligibility", "查询售后资格", "查本轮明确指定或已选本人订单能否申请售后、可退金额和期限。通用规则使用 shop_rules。",
						NoArgs.class, args -> eligibility()),
				turn.tool("refund_progress", "查询退款进度", "查本人已有退款申请。优先本轮退款编号、明确订单或会话关联。仅用于个人进度；如何查看进度或一般到账时间用 shop_rules。无法查询实际到账数量、日期。",
						NoArgs.class, args -> refundProgress()),
				simple("shopping_cart", "查询购物车", "查本人购物车商品、规格、数量和库存提示。", "query_cart"),
				turn.tool("favorites", "查询我的收藏",
						"查本人收藏的商品（按收藏时间从新到旧），返回商品、价格、库存和收藏时间。keyword 为商品名称关键词；fromDate、throughDate 为包含首尾的日期，格式 YYYY-MM-DD；三个参数均可省略，未指定时查全部收藏。今天是 " + today + "。",
						PersonalRecords.class, args -> personalRecords.queryFavorites(userId, args.keyword(), args.fromDate(), args.throughDate())),
				turn.tool("browse_history", "查询浏览记录",
						"查本人商品浏览记录（按最后浏览时间从新到旧），返回商品、价格和最后浏览时间。keyword 为商品名称关键词；fromDate、throughDate 为包含首尾的日期，格式 YYYY-MM-DD；三个参数均可省略，未指定时查最近记录。今天是 " + today + "。",
						PersonalRecords.class, args -> personalRecords.queryBrowseHistory(userId, args.keyword(), args.fromDate(), args.throughDate())),
				turn.tool("owned_coupons", "查询我的优惠券", "查本人券包，expiresThisWeek=true 表示只查本周到期。",
						Coupons.class, args -> {
							var intent = new IntentResult();
							intent.setCouponExpiresThisWeek(Boolean.TRUE.equals(args.expiresThisWeek()));
							return handler("query_coupon", intent);
						}),
				simple("claimable_coupons", "查询可领取优惠券", "查本人在领券中心可领取的券。", "query_claimable_coupons"),
				simple("points_balance", "查询积分余额", "查本人的积分余额。", "query_points"),
				turn.tool("points_redemption", "查询积分兑换", "查本人积分兑换条件、余额和差额。keyword 可填券名关键词，省略时列出可兑换券。",
						Keyword.class, args -> pointsRedemption(args.keyword())),
				simple("promotions", "查询促销活动", "查商城当前促销活动。", "query_promotion"),
				simple("seckill", "查询秒杀活动", "查商城当前秒杀活动。", "query_seckill"),
				turn.tool("shop_rules", "检索商城规则", "查询通用规则。topic 填具体规则主题，不带订单号、地址、姓名等个人信息。引用返回的资料编号。",
						Topic.class, args -> rules(args.topic())));
		return categoriesHandled ? callbacks.stream()
				.filter(callback -> !"categories".equals(callback.getToolDefinition().name())).toList() : callbacks;
	}

	private ToolCallback simple(String name, String label, String description, String intent) {
		return turn.tool(name, label, description, NoArgs.class, args -> handler(intent, new IntentResult()));
	}

	private String handler(String key, IntentResult intent) {
		AiIntentHandler handler = handlers.get(key);
		if (handler == null) throw new IllegalStateException("missing handler");
		return handler.handle(intent, userId);
	}

	private String product(String keyword) {
		if (hasPriceQuestion()) return readPriceQuote();
		String term = clean(keyword, 100);
		if (term != null) return queryProduct(term);
		return productId == null ? "请提供商品名称或先选中商品。" : context.queryCurrentProduct(productId);
	}

	private String queryProduct(String term) {
		var intent = new IntentResult();
		intent.setKeyword(term);
		return handler("query_product", intent);
	}

	boolean hasPriceQuestion() {
		return priceTarget != null;
	}

	String verifiedPriceQuote() {
		try {
			return readPriceQuote();
		} catch (RuntimeException error) {
			log.warn("AI 商品报价查询失败: {}", error.getClass().getSimpleName());
			return "暂时无法核实商品价格，请稍后查看商品详情。";
		}
	}

	private String readPriceQuote() {
		if (priceQueryStarted.compareAndSet(false, true)) {
			if (priceTarget.isEmpty() || priceTarget.matches("这(?:款|件|个)(?:[\\p{IsHan}]{1,6})?|它")) {
				priceQuote = productId == null ? "请提供商品名称或先选中商品。"
						: context.queryCurrentProduct(productId) + "\n券后价以本人可用优惠券及结算预览为准。";
			} else {
				priceQuote = queryProduct(priceTarget);
			}
		}
		// 工具超时退出后，报价降级直接提示不可用，避免等待或重跑尚未结束的查询。
		return Objects.requireNonNull(priceQuote, "商品报价查询尚无结果");
	}

	private static String priceTarget(String question) {
		String text = question.strip();
		var matcher = PRICE_QUESTION.matcher(text);
		if (!matcher.matches() || NON_PRODUCT_PRICE.matcher(text).find()) return null;
		return matcher.group(1).strip();
	}

	private String orderDetails() {
		Order order = ownedOrder();
		return order == null ? missingOrder() : context.describeCurrentOrder(order);
	}

	private String eligibility() {
		Order order = ownedOrder();
		return order == null ? missingOrder() : eligibility.describe(userId, order.getId());
	}

	private Order ownedOrder() {
		if (!orderResolved) {
			if (explicitOrderNo != null) ownedOrder = context.findOrder(userId, null, explicitOrderNo, false);
			else if (orderId != null) ownedOrder = context.findCurrentOrder(userId, orderId, false);
			orderResolved = true;
			if (ownedOrder != null && explicitOrderNo != null && !Objects.equals(orderId, ownedOrder.getId())) {
				Long id = ownedOrder.getId();
				turn.rememberAssociation(() -> persistence.updateContext(userId, sessionId, AiSession.ContextType.ORDER, id));
			}
		}
		return ownedOrder;
	}

	private String missingOrder() {
		return orderId != null || explicitOrderNo != null ? "找不到该本人订单，请核对订单号或从我的订单重新选择。"
				: "请先从我的订单选择需要咨询的订单，或提供本人订单号。";
	}

	private String orderStats(OrderStats args) {
		String mode = args.mode();
		if (mode == null || !Set.of("count", "list", "separate").contains(mode)) throw new IllegalArgumentException("订单统计模式无效");
		List<Integer> statuses = args.statuses();
		if (statuses != null && (statuses.isEmpty() || statuses.size() > 5
				|| statuses.stream().anyMatch(status -> status == null || status < 0 || status > 4))) {
			throw new IllegalArgumentException("订单状态参数无效");
		}
		var distinct = statuses == null ? null : statuses.stream().distinct().toList();
		if ("separate".equals(mode)) return context.queryOrderCounts(userId, distinct);
		return context.queryOrders(userId, distinct, mode);
	}

	private String refundProgress() {
		Long target = explicitRefundId != null ? explicitRefundId : explicitOrderNo == null ? refundId : null;
		if (target != null) {
			String result = refunds.findContext(userId, target);
			if (result == null) return "找不到该本人退款，请核对退款编号或打开退款详情。";
			if (explicitRefundId != null && !Objects.equals(refundId, target)) {
				turn.rememberAssociation(() -> persistence.updateContext(userId, sessionId, AiSession.ContextType.REFUND, target));
			}
			return result;
		}
		if (orderId != null || explicitOrderNo != null) {
			Order order = ownedOrder();
			return order == null ? missingOrder() : refunds.queryRefunds(userId, order.getId());
		}
		return refunds.queryMyRefunds(userId, null);
	}

	private String pointsRedemption(String keyword) {
		if (handlers.get("query_points_mall") instanceof PointsMallIntentHandler points) {
			return points.queryFacts(userId, clean(keyword, 100));
		}
		return handler("query_points_mall", new IntentResult());
	}

	private String rules(String topic) {
		String query = clean(topic, 160);
		if (query == null) query = question;
		return turn.rulesResult(knowledge.lookup(rag, query));
	}

	private static String clean(String value, int limit) {
		if (value == null || value.isBlank()) return null;
		String stripped = value.strip();
		return stripped.length() <= limit ? stripped : stripped.substring(0, limit);
	}

	record NoArgs() {}
	record Keyword(String keyword) {}
	record Topic(String topic) {}
	record Coupons(Boolean expiresThisWeek) {}
	record PersonalRecords(String keyword, String fromDate, String throughDate) {}
	record OrderStats(@JsonProperty(required = true) String mode, List<Integer> statuses) {}
}
