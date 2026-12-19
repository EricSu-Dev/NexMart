package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO.AnalysisBasis;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO.Status;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
class ProductPriceAnalysisCache {
	private static final String PREFIX = "NexMart:ai:product-price-analysis:";
	private static final Duration LOCK_TTL = Duration.ofSeconds(15);
	private static final Duration VALID_TTL = Duration.ofHours(24);
	private static final Duration EVIDENCE_ONLY_TTL = Duration.ofMinutes(2);
	private static final Duration GUIDANCE_TTL = Duration.ofMinutes(10);
	private static final DefaultRedisScript<Long> RATE = new DefaultRedisScript<>("""
			local count = redis.call('INCR', KEYS[1])
			if count == 1 then redis.call('EXPIRE', KEYS[1], 60) end
			return count
			""", Long.class);
	private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>("""
			if redis.call('GET', KEYS[1]) == ARGV[1] then
			    return redis.call('DEL', KEYS[1])
			end
			return 0
			""", Long.class);
	private static final DefaultRedisScript<Long> STORE = new DefaultRedisScript<>("""
			if redis.call('GET', KEYS[1]) == ARGV[1] then
			    redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
			    return 1
			end
			return 0
			""", Long.class);
	private final StringRedisTemplate redis;
	private final ObjectMapper mapper;

	Access checkRate(Long userId) {
		try {
			Long count = redis.execute(RATE, List.of(PREFIX + "rate:" + userId));
			if (count == null) return Access.UNAVAILABLE;
			return count > 10 ? Access.LIMITED : Access.ALLOWED;
		} catch (DataAccessException ex) {
			log.warn("Price analysis rate limit status=unavailable");
			return Access.UNAVAILABLE;
		}
	}

	ProductPriceAnalysisVO get(String key) {
		try {
			String value = redis.opsForValue().get(entryKey(key, "result"));
			if (value == null) return null;
			var analysis = mapper.readValue(value, ProductPriceAnalysisVO.class);
			return ttlFor(analysis) == null ? null : analysis;
		} catch (DataAccessException ex) {
			log.warn("Price analysis cache read status=unavailable");
			throw ex;
		} catch (JsonProcessingException ex) {
			log.warn("Price analysis cache read status=unavailable");
			return null;
		}
	}

	void put(String key, String owner, ProductPriceAnalysisVO analysis) {
		Duration ttl = ttlFor(analysis);
		if (ttl == null) return;
		try {
			// 只有仍持有锁的请求才可写入，超时请求不能覆盖后来请求的结果。
			redis.execute(STORE, List.of(entryKey(key, "lock"), entryKey(key, "result")), owner,
					mapper.writeValueAsString(analysis), Long.toString(ttl.toSeconds()));
		} catch (DataAccessException | JsonProcessingException ex) {
			log.warn("Price analysis cache write status=unavailable");
		}
	}

	private static Duration ttlFor(ProductPriceAnalysisVO result) {
		if (result == null || result.sources() == null || result.references() == null) return null;
		boolean hasGuidance = hasText(result.analysis()) && hasText(result.advice());
		if (result.status() == Status.SUPPORTED && result.analysisBasis() == AnalysisBasis.SAME_PRODUCT
				&& result.sources().size() >= 2 && result.references().isEmpty() && hasText(result.searchedAt())
				&& result.marketLow() != null && result.marketHigh() != null) {
			return hasGuidance ? VALID_TTL : EVIDENCE_ONLY_TTL;
		}
		if (result.status() != Status.INSUFFICIENT || !hasGuidance || !result.sources().isEmpty()
				|| result.marketLow() != null || result.marketHigh() != null) return null;
		boolean local = result.analysisBasis() == AnalysisBasis.PRODUCT_ONLY && result.references().isEmpty();
		boolean web = result.analysisBasis() == AnalysisBasis.WEB_CONTEXT && !result.references().isEmpty()
				&& hasText(result.searchedAt());
		return local || web ? GUIDANCE_TTL : null;
	}

	private static boolean hasText(String value) {
		return value != null && !value.isBlank();
	}

	Access tryLock(String key, String owner) {
		try {
			Boolean acquired = redis.opsForValue().setIfAbsent(entryKey(key, "lock"), owner, LOCK_TTL);
			if (acquired == null) return Access.UNAVAILABLE;
			return acquired ? Access.ALLOWED : Access.LIMITED;
		} catch (DataAccessException ex) {
			log.warn("Price analysis cache lock status=unavailable");
			return Access.UNAVAILABLE;
		}
	}

	void unlock(String key, String owner) {
		try {
			redis.execute(UNLOCK, List.of(entryKey(key, "lock")), owner);
		} catch (DataAccessException ex) {
			log.warn("Price analysis cache unlock status=unavailable");
		}
	}

	private static String entryKey(String key, String suffix) {
		return PREFIX + "v4:{" + key + "}:" + suffix;
	}

	enum Access { ALLOWED, LIMITED, UNAVAILABLE }
}
