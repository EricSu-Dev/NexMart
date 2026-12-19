package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO.AnalysisBasis;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO.Source;
import com.nex.nexmart.model.vo.product.ProductPriceAnalysisVO.Status;
import com.nex.nexmart.service.ai.ProductPriceAnalysisCache.Access;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
public class AiProductPriceAnalysisService {
	static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
	private static final Duration EXTERNAL_BUDGET = Duration.ofSeconds(9);
	private static final AiStructuredOutput OUTPUT = new AiStructuredOutput(ModelChoice.class);
	private static final String LOCAL_ADVICE = "可先核对本站标价与活动价。个人券后价以结算页为准。";
	private final ProductService products;
	private final ProductSpecService specs;
	private final PromotionService promotions;
	private final TavilyPriceSearchClient searchClient;
	private final ProductPriceAnalysisCache cache;
	private final ChatClient chatClient;
	private final AiObservability observability;
	private final Duration externalBudget;
	private final Semaphore modelSlots = new Semaphore(8);

	@Autowired
	AiProductPriceAnalysisService(ProductService products, ProductSpecService specs, PromotionService promotions,
	                              TavilyPriceSearchClient searchClient, ProductPriceAnalysisCache cache,
	                              OpenAiChatModel model, AiObservability observability) {
		this(products, specs, promotions, searchClient, cache, singleAttemptClient(model), observability);
	}

	static ChatClient singleAttemptClient(OpenAiChatModel model) {
		var options = ((OpenAiChatOptions) model.getDefaultOptions()).copy();
		options.setInternalToolExecutionEnabled(false);
		return ChatClient.create(model.mutate().defaultOptions(options)
				.retryTemplate(RetryTemplate.builder().maxAttempts(1).build()).build());
	}

	AiProductPriceAnalysisService(ProductService products, ProductSpecService specs, PromotionService promotions,
	                              TavilyPriceSearchClient searchClient, ProductPriceAnalysisCache cache,
	                              ChatClient chatClient, AiObservability observability) {
		this(products, specs, promotions, searchClient, cache, chatClient, observability, EXTERNAL_BUDGET);
	}

	AiProductPriceAnalysisService(ProductService products, ProductSpecService specs, PromotionService promotions,
	                              TavilyPriceSearchClient searchClient, ProductPriceAnalysisCache cache,
	                              ChatClient chatClient, AiObservability observability, Duration externalBudget) {
		this.products = products;
		this.specs = specs;
		this.promotions = promotions;
		this.searchClient = searchClient;
		this.cache = cache;
		this.chatClient = chatClient;
		this.observability = observability;
		this.externalBudget = externalBudget;
	}

	public ProductPriceAnalysisVO analyze(Long userId, Long productId, Long specId) {
		Offer offer = currentOffer(productId, specId);
		if (!allowed(cache.checkRate(userId))) return productOnly(offer, Status.UNAVAILABLE, null);

		boolean configured = searchClient.configured();
		String key = offer.cacheKey();
		try {
			var cached = configured ? cache.get(key) : null;
			if (cached != null) return cached;
			String owner = UUID.randomUUID().toString();
			if (!allowed(cache.tryLock(key, owner))) return productOnly(offer, Status.UNAVAILABLE, null);
			try {
				// 另一实例可能刚写完结果并释放了锁。
				cached = configured ? cache.get(key) : null;
				if (cached != null) return cached;
				var result = analyzeOffer(offer, configured);
				cache.put(key, owner, result);
				return result;
			} finally {
				cache.unlock(key, owner);
			}
		} catch (DataAccessException ex) {
			return productOnly(offer, Status.UNAVAILABLE, null);
		}
	}

	private ProductPriceAnalysisVO analyzeOffer(Offer offer, boolean configured) {
		long deadline = System.nanoTime() + externalBudget.toNanos();
		if (!configured) return guidance(offer, Status.UNAVAILABLE, null, List.of(), deadline);
		var identity = ProductPriceEvidence.identify(offer.name(), offer.description(), offer.specName());
		if (identity == null) return guidance(offer, Status.INSUFFICIENT, null, List.of(), deadline);
		var search = searchClient.search(identity.query());
		String searchedAt = search.searchedAt() == null ? null : search.searchedAt().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
		if (search.state() == TavilyPriceSearchClient.State.RATE_LIMITED)
			return productOnly(offer, Status.UNAVAILABLE, searchedAt);
		if (search.state() != TavilyPriceSearchClient.State.SUCCESS)
			return guidance(offer, Status.UNAVAILABLE, searchedAt, List.of(), deadline);
		var sources = ProductPriceEvidence.verify(identity, search.hits(), search.searchedAt().toLocalDate());
		if (sources.size() < 2) return guidance(offer, Status.INSUFFICIENT, searchedAt, search.hits(), deadline);

		var prices = sources.stream().map(Source::price).sorted(Comparator.naturalOrder()).toList();
		BigDecimal low = prices.getFirst();
		BigDecimal high = prices.getLast();
		var wording = withinBudget(() -> explainOnce(offer, low, high, sources.size()), deadline);
		return new ProductPriceAnalysisVO(Status.SUPPORTED, offer.current(), offer.original(), low, high,
				wording == null ? null : wording.analysis(), wording == null ? null : wording.advice(), sources, searchedAt,
				AnalysisBasis.SAME_PRODUCT, List.of());
	}

	private ProductPriceAnalysisVO guidance(Offer offer, Status status, String searchedAt,
	                                       List<TavilyPriceSearchClient.SearchHit> hits, long deadline) {
		var catalog = ProductPriceGuidance.catalog(offer.name(), offer.description(), offer.specName());
		var context = ProductPriceContext.select(catalog, hits);
		if (catalog.facts().isEmpty() && context.isEmpty()) return productOnly(offer, status, searchedAt);
		var wording = withinBudget(() -> ProductPriceGuidance.explain(chatClient, catalog,
				offer.original(), offer.current(), context), deadline);
		if (wording == null) return productOnly(offer, status, searchedAt);
		var basis = wording.references().isEmpty() ? AnalysisBasis.PRODUCT_ONLY : AnalysisBasis.WEB_CONTEXT;
		return new ProductPriceAnalysisVO(status, offer.current(), offer.original(), null, null,
				wording.analysis(), wording.advice(), List.of(), searchedAt, basis, wording.references());
	}

	private <T> T withinBudget(Callable<T> call, long deadline) {
		if (chatClient == null || System.nanoTime() >= deadline || !modelSlots.tryAcquire()) return null;
		long started = System.nanoTime();
		var task = new FutureTask<>(call);
		Thread.startVirtualThread(() -> {
			try {
				task.run();
			} finally {
				modelSlots.release();
			}
		});
		var outcome = AiObservability.Result.FAILURE;
		try {
			T wording = task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
			if (wording != null) outcome = AiObservability.Result.SUCCESS;
			return wording;
		} catch (TimeoutException ex) {
			outcome = AiObservability.Result.TIMEOUT;
			task.cancel(true);
			return null;
		} catch (InterruptedException ex) {
			outcome = AiObservability.Result.CANCELLED;
			task.cancel(true);
			Thread.currentThread().interrupt();
			return null;
		} catch (ExecutionException ex) {
			return null;
		} finally {
			observability.recordToolCall("product_price_explanation", outcome, System.nanoTime() - started);
		}
	}

	private Wording explainOnce(Offer offer, BigDecimal low, BigDecimal high, int size) throws JsonProcessingException {
		String relation = offer.current().compareTo(low) < 0 ? "below"
				: offer.current().compareTo(high) > 0 ? "above" : "within";
		var reply = OUTPUT.callOnce(chatClient, """
				你是商城价格解读助手。只根据已核实的同款样本和本站当前公开价格，选择表述及下单前的核对建议。
				relation 必须等于给定的价格关系。advice 只能为 warranty（版本和保修）或 checkout（运费和结算）。
				样本不是全网价格。价格不含结算时的个人券。禁止调用工具，不输出解释或其他事实。
				""", """
				人民币元。本站标价 %s，当前公开价格 %s；同款报价样本数 %d、最低 %s、最高 %s。价格关系 %s。
				""".formatted(offer.original().toPlainString(), offer.current().toPlainString(), size,
				low.toPlainString(), high.toPlainString(), relation));
		if (reply == null || !relation.equals(reply.path("relation").asText())) return null;
		String advice = switch (reply.path("advice").asText()) {
			case "warranty" -> "下单前可核对所选规格与保修条件，个人券后价以结算页为准。";
			case "checkout" -> "下单前可核对运费与结算总价，个人券后价以结算页为准。";
			default -> null;
		};
		if (advice == null) return null;
		String comparison = switch (relation) {
			case "below" -> "低于本次同款参考报价的最低价";
			case "above" -> "高于本次同款参考报价的最高价";
			default -> "处于本次同款参考报价的范围内";
		};
		String priceLabel = offer.current().compareTo(offer.original()) < 0 ? "本站当前活动价" : "本站当前售价";
		return new Wording(priceLabel + comparison + "。", advice);
	}

	private Offer currentOffer(Long productId, Long specId) {
		var product = products.getById(productId);
		if (product == null || !ProductStatusConstant.LISTED.equals(product.getStatus())) {
			throw new BusinessException("商品不存在或不可售");
		}
		boolean hasSpec = Integer.valueOf(1).equals(product.getHasSpec());
		if (hasSpec != (specId != null)) {
			throw new BusinessException(hasSpec ? "请先选择商品规格" : "该商品无需选择规格");
		}
		var spec = specId == null ? null : specs.getById(specId);
		if (specId != null && (spec == null || !Objects.equals(spec.getProductId(), productId))) {
			throw new BusinessException("规格不存在或不属于当前商品");
		}
		Integer stock = spec == null ? product.getStock() : spec.getStock();
		if (product.getStock() == null || product.getStock() <= 0 || stock == null || stock <= 0) {
			throw new BusinessException("所选商品或规格已售罄");
		}
		BigDecimal original = product.getPrice();
		if (original == null || original.signum() < 0) throw new BusinessException("该商品暂无有效价格");
		Promotion promotion = promotions.getActivePromotion(productId, product.getCategoryId(), original);
		BigDecimal discounted = promotions.calcDiscountedPrice(original, promotion);
		BigDecimal current = discounted == null || discounted.signum() < 0 ? original : original.min(discounted);
		String specName = spec == null ? null : Objects.toString(spec.getSpecName(), "");
		return new Offer(productId, product.getCategoryId(), specId, product.getName(), product.getDescription(),
				specName, original, current, promotion);
	}

	private static boolean allowed(Access access) {
		if (access == Access.LIMITED) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS);
		return access == Access.ALLOWED;
	}

	private static ProductPriceAnalysisVO productOnly(Offer offer, Status status, String searchedAt) {
		return new ProductPriceAnalysisVO(status, offer.current(), offer.original(),
				null, null, null, LOCAL_ADVICE, List.of(), searchedAt, AnalysisBasis.PRODUCT_ONLY, List.of());
	}

	private record ModelChoice(@JsonProperty(required = true) String relation,
	                           @JsonProperty(required = true) String advice) {}
	private record Wording(String analysis, String advice) {}

	private record Offer(Long id, Long categoryId, Long specId, String name, String description, String specName,
	                     BigDecimal original, BigDecimal current, Promotion promotion) {
		String cacheKey() {
			try {
				var digest = MessageDigest.getInstance("SHA-256");
				for (Object part : Arrays.asList(id, categoryId, specId, name, description, specName,
						original.stripTrailingZeros(), current.stripTrailingZeros(),
						promotion == null ? null : promotion.getId(),
						promotion == null ? null : promotion.getStartTime(),
						promotion == null ? null : promotion.getEndTime())) {
					String field = part == null ? "-1:" : part.toString().length() + ":" + part;
					digest.update(field.getBytes(StandardCharsets.UTF_8));
				}
				return id + ":" + (specId == null ? "none" : specId) + ":" + HexFormat.of().formatHex(digest.digest());
			} catch (NoSuchAlgorithmException ex) {
				throw new IllegalStateException("SHA-256 unavailable", ex);
			}
		}
	}
}
