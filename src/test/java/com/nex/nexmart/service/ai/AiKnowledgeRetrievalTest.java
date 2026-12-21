package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.controller.admin.RagAdminController;
import com.nex.nexmart.mapper.base.AiKnowledgeMapper;
import com.nex.nexmart.model.entity.ai.AiKnowledge;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.service.ai.rag.DashScopeEmbeddingClient;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagChunkRepository;
import com.nex.nexmart.service.ai.rag.RagDocumentLoader;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagIndexedChunk;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static com.nex.nexmart.service.ai.rag.RagSearchResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class AiKnowledgeRetrievalTest {
	/**
	 * 离线概念向量替身：把文本中出现过的商城概念映射到固定维度并赋固定权重，模拟语义嵌入。
	 * 向量只由文本本身决定，不读取题目、期望章节或测试用例，因此不会直接返回预期答案。
	 * 真实百炼 text-embedding-v4 的召回率不在离线测试范围内，上线后需用管理员检索接口复核。
	 */
	private static final Map<String, Concept> CONCEPTS = concepts();

	@Test
	void retrievesSixteenChaptersForTaskQuestionsWithTextDerivedEmbeddingStub() throws IOException {
		List<PromptCase> cases = List.of(
				new PromptCase("如何清掉 AI 搜索的上次预算？", "AI 搜索与继续筛选", "取消预算"),
				new PromptCase("为什么购物车推荐和首页不同？", "为你推荐与推荐理由", "排除购物车中已有的商品"),
				new PromptCase("单件零元可以吗？", "购物车与下单", "活动价可以为 0 元"),
				new PromptCase("整单实付零元能提交吗？", "购物车与下单", "无法提交"),
				new PromptCase("只有一件商品有促销还能用订单券吗？", "优惠券与促销", "不能再用订单券"),
				new PromptCase("没有促销时商品券和订单券能一起用吗？", "优惠券与促销", "先抵扣"),
				new PromptCase("领取截止后已领的券还能用吗？", "领券中心与我的券包", "有效期"),
				new PromptCase("待付款订单取消后券去哪了？", "结算用券建议与取消返券", "返还"),
				new PromptCase("积分够为什么换不了券？", "积分与签到", "无法兑换"),
				new PromptCase("秒杀排队中算成功吗？", "限时秒杀", "仅表示请求已提交"),
				new PromptCase("排队时过了领券时间怎么办？", "限时秒杀", "领券失败"),
				new PromptCase("多久不付款会取消？", "支付与订单超时", "15 分钟"),
				new PromptCase("已取消订单能再次购买吗？", "我的订单与再次购买", "再次购买"),
				new PromptCase("商品改名后怎么找旧订单？", "我的订单与再次购买", "下单时的名称"),
				new PromptCase("退货七天从哪天算？", "退货与退款", "订单完成时起算"),
				new PromptCase("撤销后能重新申请吗？", "退货与退款", "重新申请"),
				new PromptCase("退款已完成为什么还没到账？", "退货与退款", "原支付渠道"),
				new PromptCase("忘记密码，登录不上怎么办", "账号与个人资料", "重置密码"),
				new PromptCase("确认收货后从哪评价", "商品与评价", "评价"),
				new PromptCase("结算时在哪用优惠券和选地址", "购物车与下单", "核对收货地址"),
				new PromptCase("待付款订单多长时间自动关闭", "支付与订单超时", "15 分钟"),
				new PromptCase("拿到包裹后在哪里点确认", "发货与确认收货", "确认收货"),
				new PromptCase("怎么查退款进度", "退货与退款", "售后详情"),
				new PromptCase("商品券和订单券分别怎么用", "优惠券与促销", "商品券"),
				new PromptCase("签到拿到的积分能换什么", "积分与签到", "积分商城"),
				new PromptCase("秒杀有每人购买数量限制吗", "限时秒杀", "个人限额"),
				new PromptCase("怎样联系人工客服，能发图吗", "人工客服", "图片"),
				new PromptCase("普通商品有没有两年保修期", "商品与评价", "买家评价"),
				new PromptCase("分类页怎么按价格筛选和排序", "商品搜索与分类筛选", "排序"),
				new PromptCase("帮你推荐商品是怎么排的", "为你推荐与推荐理由", "推荐理由"),
				new PromptCase("领券中心为什么领不了券", "领券中心与我的券包", "无法领取"),
				new PromptCase("结算页的用券建议准不准", "结算用券建议与取消返券", "用券建议"),
				new PromptCase("订单号搜不到订单怎么办", "我的订单与再次购买", "订单号"));
		var rag = conceptRetrieval();
		var knowledge = new AiKnowledgeService(mapper(query -> fail("健康检索不得读取关键词库")));
		List<String> trace = new ArrayList<>();
		for (PromptCase item : cases) {
			var result = knowledge.lookup(rag, item.question());
			assertEquals(FOUND, result.status(), item.question());
			assertEquals(item.title(), result.hits().getFirst().chunk().title(), item.question());
			assertTrue(result.hits().getFirst().chunk().content().contains(item.evidence()), item.question());
			assertTrue(result.hits().size() <= 3, item.question());
			assertEquals(result.hits().size(), result.hits().stream().map(hit -> hit.chunk().title()).distinct().count(),
					item.question());
			trace.add(item.question() + " => 期望=" + item.title() + " | Top3=" + result.hits().stream()
					.map(hit -> hit.chunk().title() + "(" + String.format(Locale.ROOT, "%.3f", hit.score()) + ")")
					.toList() + " | 关键事实=" + item.evidence());
		}
		assertEquals(new RagDocumentLoader().load().stream()
						.map(RagChunk::title).collect(java.util.stream.Collectors.toSet()),
				cases.stream().map(PromptCase::title).collect(java.util.stream.Collectors.toSet()));
		System.out.println("RAG 离线命中核对（概念向量替身 + 真实加载器/评分/阈值）\n" + String.join("\n", trace));
	}

	@Test
	void healthyRetrievalRejectsLowRelevanceWithoutKeywordFallback() throws IOException {
		var rag = conceptRetrieval();
		var knowledge = new AiKnowledgeService(mapper(query -> fail("健康检索低相关不得读取关键词库")));
		for (String question : List.of("怎么取消会员", "支持微信支付吗", "怎么删除浏览记录")) {
			var result = knowledge.lookup(rag, question);
			assertEquals(INSUFFICIENT, result.status(), question);
			assertTrue(result.hits().isEmpty(), question);
			assertEquals("暂未查到相关规定。", result.notice(), question);
		}
	}

	@Test
	void keywordFallbackCoversAllChaptersAndTaskQuestionsWhenVectorIndexUnavailable() throws IOException {
		var enabledRules = seedRules();
		var unavailable = retrieval(false, List.of(), query -> fail("未配置不调用向量服务"));
		var knowledge = new AiKnowledgeService(mapper(ignored -> enabledRules));
		List<PromptCase> cases = List.of(
				new PromptCase("如何清掉 AI 搜索的上次预算？", "AI 搜索与继续筛选", "取消预算"),
				new PromptCase("为什么购物车推荐和首页不同？", "为你推荐与推荐理由", "排除购物车中已有的商品"),
				new PromptCase("单件零元可以吗？", "购物车与下单", "活动价"),
				new PromptCase("整单实付零元能提交吗？", "购物车与下单", "无法提交"),
				new PromptCase("只有一件商品有促销还能用订单券吗？", "优惠券与促销", "不能再用订单券"),
				new PromptCase("没有促销时商品券和订单券能一起用吗？", "优惠券与促销", "先抵扣"),
				new PromptCase("领取截止后已领的券还能用吗？", "领券中心与我的券包", "有效期"),
				new PromptCase("待付款订单取消后券去哪了？", "结算用券建议与取消返券", "返还"),
				new PromptCase("积分够为什么换不了券？", "积分与签到", "无法兑换"),
				new PromptCase("秒杀排队中算成功吗？", "限时秒杀", "仅表示请求已提交"),
				new PromptCase("排队时过了领券时间怎么办？", "限时秒杀", "领券失败"),
				new PromptCase("多久不付款会取消？", "支付与订单超时", "15 分钟"),
				new PromptCase("已取消订单能再次购买吗？", "我的订单与再次购买", "再次购买"),
				new PromptCase("商品改名后怎么找旧订单？", "我的订单与再次购买", "下单时的名称"),
				new PromptCase("退货七天从哪天算？", "退货与退款", "订单完成时起算"),
				new PromptCase("撤销后能重新申请吗？", "退货与退款", "重新申请"),
				new PromptCase("退款已完成为什么还没到账？", "退货与退款", "原支付渠道"),
				new PromptCase("忘记密码怎么重置", "账号与个人资料", "验证码"),
				new PromptCase("确认收货后从哪评价", "商品与评价", "评价"),
				new PromptCase("如何确认收货", "发货与确认收货", "确认收货"),
				new PromptCase("分类页怎么按价格筛选和排序", "商品搜索与分类筛选", "排序"),
				new PromptCase("怎样联系人工客服，能发图吗", "人工客服", "图片"));
		List<String> trace = new ArrayList<>();
		for (PromptCase item : cases) {
			var result = knowledge.lookup(unavailable, item.question());
			assertEquals(FOUND, result.status(), item.question());
			assertEquals(item.title(), result.hits().getFirst().chunk().title(), item.question());
			assertTrue(result.hits().getFirst().chunk().content().contains(item.evidence()), item.question());
			trace.add(item.question() + " => 期望=" + item.title() + " | Top3=" + result.hits().stream()
					.map(hit -> hit.chunk().title() + "(" + hit.score() + ")").toList());
		}
		for (String question : List.of("订单 商品 退款", "能分享地铁月票规则吗", "明天股市怎么走")) {
			assertEquals(UNAVAILABLE, knowledge.lookup(unavailable, question).status(), question);
		}
		System.out.println("关键词回退核对（真实 ai_knowledge_seed.sql 行 + 真实评分）\n" + String.join("\n", trace));
	}

	@Test
	void trustedFallbackUsesEnabledSeedRulesOnlyWhenIndexOrProviderIsUnavailable() throws IOException {
		var enabledRules = seedRules();
		var calls = new AtomicInteger();
		var knowledge = new AiKnowledgeService(mapper(ignored -> {
			calls.incrementAndGet();
			return enabledRules;
		}));
		var example = new RagIndexedChunk(new RagDocumentLoader().load().getFirst(), List.of(1.0, 0.0), "fake", "test");
		var zeroVector = new RagIndexedChunk(example.chunk(), List.of(0.0, 0.0), "fake", "test");
		var unavailable = List.of(
				retrieval(false, List.of(example), query -> fail("未配置不调用向量服务")),
				retrieval(true, List.of(), query -> fail("空索引不调用向量服务")),
				retrieval(true, List.of(zeroVector), query -> fail("无可用索引不调用向量服务")),
				retrieval(true, List.of(example), query -> { throw new IllegalStateException("测试检索中断"); }));
		for (var rag : unavailable) {
			for (var sample : List.of(
					List.of("忘记密码怎么重置", "账号与个人资料"),
					List.of("如何申请退款", "退货与退款"),
					List.of("如何确认收货", "发货与确认收货"),
					List.of("签到之后积分怎么用", "积分与签到"))) {
				var result = knowledge.lookup(rag, sample.getFirst());
				assertEquals(FOUND, result.status(), sample.getFirst());
				assertEquals(List.of(sample.getLast()), result.hits().stream().map(hit -> hit.chunk().title()).toList());
			}
			for (String question : List.of("订单 商品 退款", "能分享地铁月票规则吗", "明天股市怎么走")) {
				assertEquals(UNAVAILABLE, knowledge.lookup(rag, question).status(), question);
			}
		}
		assertEquals(28, calls.get());
		assertEquals(UNAVAILABLE, new AiKnowledgeService(mapper(ignored -> List.of()))
				.lookup(unavailable.getFirst(), "如何申请退款").status());
		assertEquals(UNAVAILABLE, new AiKnowledgeService(mapper(ignored -> { throw new IllegalStateException("离线"); }))
				.lookup(unavailable.getFirst(), "如何申请退款").status());
	}

	@Test
	void personalQuestionsRouteToAuthorizedBusinessQueriesInsteadOfStaticRules() {
		var offline = new AiIntentClassifier(ChatClient.create(prompt -> {
			throw new IllegalStateException("offline");
		}), new ObjectMapper());
		IntentResult refund = offline.classify("我的退款明天到账吗？", List.of());
		assertTrue(refund.getIntents().contains("query_refund"), refund.getIntents().toString());
		assertFalse(refund.getIntents().contains("query_refund_eligibility"), refund.getIntents().toString());
		assertFalse(refund.getKnowledgeNeeded());

		var scripted = new AiIntentClassifier(ChatClient.create(prompt ->
				new ChatResponse(List.of(new Generation(new AssistantMessage(
						"{\"intents\":[\"query_points\"],\"knowledgeNeeded\":false}"))))), new ObjectMapper());
		IntentResult points = scripted.classify("我的积分还剩多少？", List.of());
		assertEquals(List.of("query_points"), points.getIntents());
		assertFalse(points.getKnowledgeNeeded());
	}

	@Test
	void adminSearchAndDiagnosticBaselineStillReturnHitLists() {
		var chunk = new RagChunk("rule", "退货与退款", "test.md", 0, "订单完成后可申请退款。");
		var rows = List.of(new RagIndexedChunk(chunk, List.of(0.0, 1.0), "fake", "test"));
		var rag = retrieval(true, rows, query -> List.of(1.0, 0.0));
		var admin = new RagAdminController(null, rag, null, null);
		assertTrue(admin.search("退款多久到账").getData().isEmpty());
		assertEquals(chunk, admin.baseline("退款多久到账").getData().getFirst().chunk());
	}

	static RagRetrievalService retrieval(boolean configured, List<RagIndexedChunk> indexed,
	                                     Function<String, List<Double>> vector) {
		var embeddings = new DashScopeEmbeddingClient(RestClient.builder(), configured ? "local-test-only" : "",
				"http://127.0.0.1", "fake") {
			@Override public List<Double> embedQuery(String query) { return vector.apply(query); }
		};
		var repository = new RagChunkRepository(null, null) {
			@Override public List<RagIndexedChunk> findByModel(String model) {
				assertEquals("fake", model);
				return indexed;
			}
		};
		return new RagRetrievalService(repository, embeddings);
	}

	static AiKnowledgeMapper mapper(Function<Object, List<AiKnowledge>> rows) {
		return (AiKnowledgeMapper) Proxy.newProxyInstance(AiKnowledgeMapper.class.getClassLoader(),
				new Class<?>[]{AiKnowledgeMapper.class}, (proxy, method, args) -> {
					assertEquals("selectList", method.getName());
					return rows.apply(args[0]);
				});
	}

	private RagRetrievalService conceptRetrieval() throws IOException {
		List<RagChunk> realChunks = new RagDocumentLoader().load();
		var indexed = realChunks.stream()
				.map(chunk -> new RagIndexedChunk(chunk, conceptVector(chunk.content()), "fake", "test"))
				.toList();
		return retrieval(true, indexed, AiKnowledgeRetrievalTest::conceptVector);
	}

	/**
	 * 文本 -> 概念向量：每个概念维度在文本出现其任一同义表述时取该概念的固定权重，否则为 0。
	 * 仅做字符串匹配，不依赖章节标题、题目或调用顺序。
	 */
	static List<Double> conceptVector(String text) {
		String value = text == null ? "" : text.toLowerCase(Locale.ROOT);
		List<Double> vector = new ArrayList<>(CONCEPTS.size());
		for (Concept concept : CONCEPTS.values()) {
			boolean present = false;
			for (String term : concept.terms()) {
				if (value.contains(term)) {
					present = true;
					break;
				}
			}
			vector.add(present ? concept.weight() : 0.0);
		}
		return vector;
	}

	private static Map<String, Concept> concepts() {
		var ordered = new java.util.LinkedHashMap<String, Concept>();
		ordered.put("account", new Concept(2.0, "注册", "登录", "用户名", "手机号", "密码", "验证码", "账号",
				"忘记密码", "重置密码", "个人资料", "个人中心"));
		ordered.put("profile", new Concept(0.5, "收藏", "浏览记录", "收货地址", "地址", "个人中心"));
		ordered.put("product", new Concept(1.4, "商品详情页", "详情页", "规格", "多规格", "库存", "价格", "商品",
				"品牌", "销量", "新品"));
		ordered.put("product_detail", new Concept(2.2, "商品详情", "详情页", "规格", "参数", "保修", "商品描述",
				"问 ai 助手", "助手"));
		ordered.put("review", new Concept(2.0, "评价", "买家评价", "评价总结", "评价草稿", "评论", "晒单", "生成评价", "点赞"));
		ordered.put("cart", new Concept(2.5, "购物车", "加入购物车", "勾选", "立即购买", "结算", "提交订单", "下单", "备注"));
		ordered.put("order", new Concept(0.6, "订单", "我的订单", "整单", "普通订单"));
		ordered.put("zero", new Concept(2.8, "零元", "0 元", "0元", "单件", "实付", "活动价", "整单实付"));
		ordered.put("pay", new Concept(1.6, "支付", "付款", "待付款", "去支付", "支付宝", "沙箱", "支付记录",
				"支付渠道", "支付口令", "二维码"));
		ordered.put("timeout", new Concept(2.5, "15 分钟", "15分钟", "超时", "自动取消", "自动关闭", "未付款",
				"未支付", "不付款", "多久不付款", "逾期"));
		ordered.put("cancel", new Concept(0.8, "取消", "主动取消", "已取消", "取消订单"));
		ordered.put("delivery", new Concept(2.4, "发货", "待发货", "待收货", "确认收货", "确认", "收到商品",
				"收到货", "包裹", "签收"));
		ordered.put("refund", new Concept(2.6, "退款", "退货", "售后", "退款进度", "退款申请", "到账", "退回",
				"退款金额", "原支付渠道", "寄回", "退款原因", "凭证"));
		ordered.put("deadline", new Concept(2.2, "7 天", "7天", "七天", "期限", "七天无理由", "时限", "截止后"));
		ordered.put("withdraw", new Concept(2.8, "撤销", "撤回", "取消申请", "重新申请", "重复提交"));
		ordered.put("coupon", new Concept(1.3, "优惠券", "券", "商品券", "订单券", "领券", "券包", "我的券包",
				"领券中心", "优惠活动", "兑换券"));
		ordered.put("promotion", new Concept(1.8, "促销", "优惠", "叠加", "减免", "满减", "折扣"));
		ordered.put("points", new Concept(2.2, "积分", "签到", "连续签到", "积分商城", "积分明细", "积分余额"));
		ordered.put("exchange", new Concept(2.5, "兑换", "换券", "换不了券", "能换什么", "换什么", "换取"));
		ordered.put("seckill", new Concept(2.5, "秒杀", "抢购", "抢券", "限时秒杀"));
		ordered.put("limit", new Concept(3.0, "限购", "限额", "限领", "购买数量", "数量限制", "每人", "个人限额",
				"个人限领", "剩余数量"));
		ordered.put("queue", new Concept(2.8, "排队", "排队中", "队列", "等待处理"));
		ordered.put("service", new Concept(2.0, "客服", "人工客服", "人工", "客服中心", "在线客服", "订单卡片",
				"商品卡片", "联系客服"));
		ordered.put("media", new Concept(1.6, "发图", "图片", "表情", "卡片", "上传图片"));
		ordered.put("search", new Concept(1.8, "搜索", "商品名称", "关键词", "分类页", "筛选", "价格范围", "排序",
				"销量", "新品", "商品总数"));
		ordered.put("ai_search", new Concept(2.5, "ai 搜索", "ai搜索", "继续筛选", "开始新搜索", "预算", "取消预算",
				"条件解析", "生效条件", "自然语言", "想吃点"));
		ordered.put("recommend", new Concept(2.2, "推荐", "为你推荐", "推荐理由", "推荐反馈", "热销", "猜你喜欢",
				"偏好", "选品"));
		ordered.put("coupon_advice", new Concept(2.2, "用券建议", "试算", "搭配方案", "搭配", "已选券"));
		ordered.put("return_coupon", new Concept(2.5, "返还", "返券", "取消返券", "券去哪", "券呢", "券没了", "返回到"));
		ordered.put("rebuy", new Concept(2.5, "再次购买", "重新购买", "再买", "重新加入购物车"));
		ordered.put("order_find", new Concept(2.5, "找订单", "找旧订单", "查订单", "订单号", "改名", "订单搜索",
				"搜不到订单"));
		ordered.put("claim", new Concept(2.2, "领券中心", "领取", "领取截止", "领取时间", "领券时间", "开始时间",
				"抢光", "已领", "个人限领", "无法领取", "领不了"));
		ordered.put("expire", new Concept(2.0, "有效期", "到期", "过期", "截止"));
		ordered.put("message", new Concept(1.0, "短信验证码", "消息", "聊天"));
		return java.util.Collections.unmodifiableMap(ordered);
	}

	private List<AiKnowledge> seedRules() throws IOException {
		var seed = new ClassPathResource("sql/ai_knowledge_seed.sql").getContentAsString(StandardCharsets.UTF_8);
		var matcher = Pattern.compile("\\('([^']*)', '([^']*)', '([^']*)', '([^']*)', 1\\)").matcher(seed);
		var rows = new ArrayList<AiKnowledge>();
		while (matcher.find()) {
			var rule = new AiKnowledge();
			rule.setId((long) rows.size() + 1);
			rule.setTitle(matcher.group(1));
			rule.setCategory(matcher.group(2));
			rule.setContent(matcher.group(3));
			rule.setTags(matcher.group(4));
			rule.setStatus(1);
			rows.add(rule);
		}
		assertEquals(16, rows.size());
		return rows;
	}

	private record Concept(double weight, String... terms) { }

	private record PromptCase(String question, String title, String evidence) { }
}
