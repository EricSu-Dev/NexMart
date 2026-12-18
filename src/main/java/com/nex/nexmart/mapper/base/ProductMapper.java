package com.nex.nexmart.mapper.base;

import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.model.entity.product.Product;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nex.nexmart.model.vo.product.ProductVO;
import org.apache.ibatis.annotations.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
* @author Eric
* @description 针对表【product(商品表)】的数据库操作Mapper
* @createDate 2026-03-26 12:43:26
* @Entity com.nex.nexmart.model.entity.product.Product
*/
public interface ProductMapper extends BaseMapper<Product> {

	long countByPromotionPrice(@Param("search") PromotionPriceSearch search);

	List<ProductVO> selectByPromotionPrice(@Param("search") PromotionPriceSearch search,
	                                       @Param("offset") long offset, @Param("limit") long limit);

	default PageResult<ProductVO> pageByPromotionPrice(PromotionPriceSearch search, long current, long size) {
		long total = countByPromotionPrice(search);
		if (total == 0) {
			// 用同一组筛选条件判断全量是否无匹配，避免翻到空页时改用另一组候选。
			var patterns = search.fallbackPatterns();
			if (!patterns.isEmpty()) {
				search = search.withPatterns(patterns);
				total = countByPromotionPrice(search);
			}
		}
		if (total == 0 || current - 1 > (total - 1) / size) return PageResult.of(List.of(), total, current, size);
		return PageResult.of(selectByPromotionPrice(search, (current - 1) * size, size), total, current, size);
	}

	List<Product> selectHomePreferenceCandidates(@Param("categoryIds") Set<Long> categoryIds,
	                                             @Param("excluded") Set<Long> excluded,
	                                             @Param("perCategory") int perCategory);

	record PromotionPriceSearch(String keyword, Long categoryId, BigDecimal minPrice, BigDecimal maxPrice,
	                            String sortBy, boolean ascending, boolean inStock, LocalDateTime at,
	                            boolean includeDescription, List<List<String>> keywordPatterns) {
		public PromotionPriceSearch(String keyword, Long categoryId, BigDecimal minPrice, BigDecimal maxPrice,
		                            String sortBy, boolean ascending, boolean inStock, LocalDateTime at,
		                            boolean includeDescription) {
			this(keyword, categoryId, minPrice, maxPrice, sortBy, ascending, inStock, at, includeDescription, List.of());
		}

		private List<List<String>> fallbackPatterns() {
			if (keyword == null) return List.of();
			String term = keyword.strip();
			if (term.matches("[\\p{L}\\p{N}.+-]+(?:\\s+[\\p{L}\\p{N}.+-]+){1,3}")) {
				return List.of(List.of(term.split("\\s+")));
			}
			if (!term.matches("\\p{IsHan}{4,12}")) return List.of();
			var patterns = new ArrayList<List<String>>();
			int length = term.codePointCount(0, term.length());
			for (int leftLength = 2; leftLength <= length - 2; leftLength++) {
				int split = term.offsetByCodePoints(0, leftLength);
				// 保留全部字符及顺序，每种切分都要求两段出现在同一个商品名。
				patterns.add(List.of(term.substring(0, split) + "%" + term.substring(split)));
			}
			return patterns;
		}

		private PromotionPriceSearch withPatterns(List<List<String>> patterns) {
			return new PromotionPriceSearch(keyword, categoryId, minPrice, maxPrice, sortBy, ascending,
					inStock, at, includeDescription, patterns);
		}
	}
}




