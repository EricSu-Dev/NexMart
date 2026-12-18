package com.nex.nexmart.service.ai;

import com.nex.nexmart.controller.admin.RagAdminController;
import com.nex.nexmart.mapper.base.AiKnowledgeMapper;
import com.nex.nexmart.model.entity.ai.AiKnowledge;
import com.nex.nexmart.service.ai.rag.DashScopeEmbeddingClient;
import com.nex.nexmart.service.ai.rag.RagChunkRepository;
import com.nex.nexmart.service.ai.rag.RagDocumentLoader;
import com.nex.nexmart.service.ai.rag.RagIndexedChunk;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static com.nex.nexmart.service.ai.rag.RagSearchResult.Status.*;
import static org.junit.jupiter.api.Assertions.*;

class AiKnowledgeRetrievalTest {
	@Test
	void checksFourteenPolicyAndBusinessSamplesAgainstTheRepositoryRules() throws IOException {
		record Sample(String question, String title, String mockTopic, String evidence, boolean personal) {}
		var samples = List.of(
				new Sample("忘记密码，登录不上怎么办", "账号与个人资料", "账号与个人资料", "验证码", false),
				new Sample("确认收货后从哪评价", "商品与评价", "商品与评价", "评价页面", false),
				new Sample("结算时在哪用优惠券和选地址", "购物车与下单", "购物车与下单", "结算页", false),
				new Sample("待付款订单多长时间自动关闭", "支付与订单超时", "支付与订单超时", "15 分钟", false),
				new Sample("拿到包裹后在哪里点确认", "发货与确认收货", "发货与确认收货", "确认收货", false),
				new Sample("退款多久到账，这单还能退吗", "退货与退款", "退货与退款", "没有统一的实际到账时长", false),
				new Sample("怎么查退款进度", "退货与退款", "退货与退款", "订单售后页面", false),
				new Sample("商品券和订单券分别怎么用", "优惠券与促销", "优惠券与促销", "整笔订单", false),
				new Sample("签到拿到的积分能换什么", "积分与签到", "积分与签到", "兑换订单优惠券", false),
				new Sample("秒杀有每人购买数量限制吗", "限时秒杀", "限时秒杀", "每人限购", false),
				new Sample("怎样联系人工客服，能发图吗", "人工客服", "人工客服", "图片", false),
				new Sample("普通商品有没有两年保修期", "商品与评价", "商品与评价", null, false),
				new Sample("能不能用退款购买地铁月票", null, null, null, false),
				new Sample("帮我查一下我的退款进度", null, null, null, true));
		var realChunks = new RagDocumentLoader().load();
		// 固定正交向量只控制候选相似度，词面计算、分数阈值和规则正文使用真实实现。
		var indexed = IntStream.range(0, realChunks.size())
				.mapToObj(index -> new RagIndexedChunk(realChunks.get(index), unit(index, realChunks.size() + 1), "fake", "test"))
				.toList();
		var knowledge = new AiKnowledgeService(mapper(query -> fail("健康检索不得读取关键词库")));
		for (var sample : samples) {
			if (sample.personal()) {
				var intent = AiIntentClassifier.classifyOffline(sample.question());
				assertEquals(List.of("query_refund"), intent.getIntents());
				assertFalse(intent.getKnowledgeNeeded());
				continue;
			}
			int dimension = IntStream.range(0, realChunks.size())
					.filter(index -> realChunks.get(index).title().equals(sample.mockTopic())).findFirst().orElse(realChunks.size());
			var rag = retrieval(true, indexed, query -> unit(dimension, realChunks.size() + 1));
			var result = knowledge.lookup(rag, sample.question());
			if (sample.title() == null) {
				assertEquals(INSUFFICIENT, result.status(), sample.question());
				assertTrue(result.hits().isEmpty(), sample.question());
			} else {
				assertEquals(FOUND, result.status(), sample.question());
				assertEquals(List.of(sample.title()), result.hits().stream().map(hit -> hit.chunk().title()).toList(), sample.question());
				String text = result.hits().getFirst().chunk().content();
				if (sample.evidence() == null) {
					assertFalse(text.contains("保修"), sample.question());
				} else {
					assertTrue(text.contains(sample.evidence()), sample.question());
				}
			}
		}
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
					List.of("忘记密码怎么重置", "账号注册登录与资料管理"),
					List.of("如何申请退款", "退款售后规则"),
					List.of("如何确认收货", "订单取消与确认收货"),
					List.of("签到之后积分怎么用", "积分与签到规则"))) {
				var result = knowledge.lookup(rag, sample.getFirst());
				assertEquals(FOUND, result.status(), sample.getFirst());
				assertEquals(List.of(sample.getLast()), result.hits().stream().map(hit -> hit.chunk().title()).toList());
			}
			for (String question : List.of("退款多久到账", "订单 商品 退款", "能分享地铁月票规则吗")) {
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
	void adminSearchAndDiagnosticBaselineStillReturnHitLists() {
		var chunk = new com.nex.nexmart.service.ai.rag.RagChunk("rule", "退款售后", "test.md", 0, "订单完成后可申请退款。");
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

	private static List<Double> unit(int index, int size) {
		return IntStream.range(0, size).mapToObj(i -> i == index ? 1.0 : 0.0).toList();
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
		assertEquals(10, rows.size());
		return rows;
	}
}
