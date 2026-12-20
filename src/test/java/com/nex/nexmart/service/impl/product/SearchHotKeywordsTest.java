package com.nex.nexmart.service.impl.product;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.model.entity.product.Product;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SearchHotKeywordsTest {

	@BeforeAll
	static void mapping() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "products"), Product.class);
	}

	@Test
	void hidesZeroResultHotKeywordsWithoutMutatingRedisOrQueryingPerKeyword() {
		var redis = new StubRedis(List.of("手机", "手机壳", "耳机", "薯片", "牛奶"));
		var mapperCalls = new AtomicInteger();
		var querySql = new ArrayList<String>();
		var service = new SearchServiceImpl(redis, productMapper(mapperCalls, querySql, List.of(
				product("【漫步者】Z1 Air+真无线蓝牙耳机"),
				product("乐事薯片 原味"),
				product("蒙牛纯牛奶 250ml")
		)));

		assertEquals(List.of("耳机", "薯片", "牛奶"), service.getHotKeywords());
		assertEquals(1, redis.reverseRangeCalls);
		assertEquals(0, redis.mutationCalls);
		assertEquals(1, mapperCalls.get(), "只应发起一次在售商品查询");
		assertTrue(querySql.getFirst().contains("status"));
		assertTrue(querySql.getFirst().contains("stock >"));
	}

	@Test
	void backfillsWithLowerRankedValidCandidatesAndLimitsToNine() {
		var candidates = List.of("手机", "手机壳", "甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬", "癸");
		var redis = new StubRedis(candidates);
		var service = new SearchServiceImpl(redis, productMapper(new AtomicInteger(), new ArrayList<>(), List.of(
				product("甲款耳机"), product("乙款耳机"), product("丙款耳机"),
				product("丁款耳机"), product("戊款耳机"), product("己款耳机"),
				product("庚款耳机"), product("辛款耳机"), product("壬款耳机"), product("癸款耳机")
		)));

		assertEquals(List.of("甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬"), service.getHotKeywords());
		assertEquals(0, redis.mutationCalls);
	}

	@Test
	void ignoresBlankCandidatesAndSkipsDatabaseWhenNothingCanMatch() {
		var redis = new StubRedis(List.of("  ", "手机", "手机壳"));
		var mapperCalls = new AtomicInteger();
		var service = new SearchServiceImpl(redis, productMapper(mapperCalls, new ArrayList<>(), List.of(
				product("乐事薯片 原味")
		)));

		assertEquals(List.of(), service.getHotKeywords());
		assertEquals(1, mapperCalls.get());
		assertEquals(0, redis.mutationCalls);

		var emptyRedis = new StubRedis(List.of());
		var emptyService = new SearchServiceImpl(emptyRedis, productMapper(new AtomicInteger(), new ArrayList<>(), List.of()));
		assertEquals(List.of(), emptyService.getHotKeywords());
	}

	private static Product product(String name) {
		Product product = new Product();
		product.setName(name);
		return product;
	}

	private static ProductMapper productMapper(AtomicInteger calls, List<String> sqls, List<Product> products) {
		return (ProductMapper) Proxy.newProxyInstance(ProductMapper.class.getClassLoader(),
				new Class<?>[]{ProductMapper.class}, (proxy, method, args) -> {
					if (!"selectList".equals(method.getName())) throw new AssertionError(method.getName());
					calls.incrementAndGet();
					var wrapper = (LambdaQueryWrapper<?>) args[0];
					sqls.add(wrapper.getSqlSegment());
					return products;
				});
	}

	private static final class StubRedis extends RedisTemplate<String, String> {
		private final Set<String> candidates;
		private int reverseRangeCalls;
		private int mutationCalls;

		StubRedis(List<String> candidates) {
			this.candidates = new LinkedHashSet<>(candidates);
		}

		@Override
		@SuppressWarnings("unchecked")
		public ZSetOperations<String, String> opsForZSet() {
			return (ZSetOperations<String, String>) Proxy.newProxyInstance(ZSetOperations.class.getClassLoader(),
					new Class<?>[]{ZSetOperations.class}, (proxy, method, args) -> {
						if ("reverseRange".equals(method.getName())) {
							reverseRangeCalls++;
							return candidates;
						}
						mutationCalls++;
						throw new AssertionError("不应修改共享热词数据: " + method.getName());
					});
		}
	}
}
