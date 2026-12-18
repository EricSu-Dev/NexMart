package com.nex.nexmart.service.impl.product;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.service.intf.product.SearchService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class SearchServiceImpl implements SearchService {

	private final RedisTemplate<String, String> redisTemplate;
	private final ProductMapper productMapper;
	private static final String HOT_KEY = "NexMart:search:hot";
	private static final int MAX_KEYWORD_LENGTH = 33;
	private static final int HOT_KEYWORD_LIMIT = 5;
	private static final int HOT_KEYWORD_CANDIDATES = 50;

	@Override
	public void recordKeyword(String keyword) {
		keyword = keyword.trim();// 去除首尾空格
		if (keyword.length() > MAX_KEYWORD_LENGTH) return;
		redisTemplate.opsForZSet().incrementScore(HOT_KEY, keyword, 1);
	}

	@Override
	public List<String> getHotKeywords() {
		// reverseRange从大到小, range从小到大
		Set<String> set = redisTemplate.opsForZSet().reverseRange(HOT_KEY, 0, HOT_KEYWORD_CANDIDATES - 1);
		if (set == null || set.isEmpty()) return Collections.emptyList();
		Set<String> candidates = new LinkedHashSet<>();
		for (String keyword : set) {
			if (keyword == null) continue;
			String trimmed = keyword.trim();
			if (!trimmed.isEmpty()) candidates.add(trimmed);
		}
		if (candidates.isEmpty()) return Collections.emptyList();

		// 仅用一次查询取出在售商品名，按当前普通搜索的“商品名包含关键词”口径过滤无结果热词，
		// 不修改共享热词数据，也不逐词发起搜索请求。
		List<String> onSaleNames = productMapper.selectList(new LambdaQueryWrapper<Product>()
						.select(Product::getName)
						.eq(Product::getStatus, ProductStatusConstant.LISTED)
						.gt(Product::getStock, 0))
				.stream()
				.map(Product::getName)
				.filter(Objects::nonNull)
				.map(name -> name.toLowerCase(Locale.ROOT))
				.toList();

		List<String> result = new ArrayList<>(HOT_KEYWORD_LIMIT);
		for (String keyword : candidates) {
			String needle = keyword.toLowerCase(Locale.ROOT);
			if (onSaleNames.stream().anyMatch(name -> name.contains(needle))) {
				result.add(keyword);
				if (result.size() >= HOT_KEYWORD_LIMIT) break;
			}
		}
		return result;
	}

	// 每天凌晨3点将score衰减10%，并删除score小于1的关键词
	@Scheduled(cron = "0 0 3 * * ?")  // 每天凌晨3点执行
	public void decayHotKeywords() {
		Set<ZSetOperations.TypedTuple<String>> tuples =
				redisTemplate.opsForZSet().rangeWithScores(HOT_KEY, 0, -1);
		if (tuples == null || tuples.isEmpty()) return;

		tuples.forEach(tuple -> {
			double newScore = tuple.getScore() * 0.9;
			if (newScore < 1) {
				// score过低直接删掉，避免ZSet无限膨胀
				redisTemplate.opsForZSet().remove(HOT_KEY, tuple.getValue());
			} else {
				redisTemplate.opsForZSet().add(HOT_KEY, tuple.getValue(), newScore);
			}
		});
	}
}
