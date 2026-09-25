package com.nex.nexmart.service.ai;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.nex.nexmart.mapper.base.CategoryMapper;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.vo.AiSearchSuggestVO;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.intf.product.ProductService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AiSearchService {

	private final CategoryMapper categoryMapper;
	private final ProductService productService;

	public AiSearchSuggestVO suggest(String keyword) {
		String query = keyword == null ? "" : keyword.trim();
		AiSearchSuggestVO vo = new AiSearchSuggestVO();
		if (query.isEmpty() || query.length() > 100) {
			vo.setMessage("请输入有效的搜索词");
			vo.setProducts(List.of());
			return vo;
		}

		// 公开搜索接口使用数据库查询，避免每次输入都调用模型。
		List<Product> products = productService.lambdaQuery()
				.eq(Product::getStatus, 1)
				.and(w -> w.like(Product::getName, query)
						.or().like(Product::getDescription, query))
				.orderByDesc(Product::getSales)
				.last("limit 8")
				.list();
		if (products.isEmpty()) {
			List<Long> categoryIds = categoryMapper.selectList(
					new LambdaQueryWrapper<Category>().like(Category::getName, query))
					.stream().map(Category::getId).toList();
			if (!categoryIds.isEmpty()) {
				products = productService.lambdaQuery()
						.eq(Product::getStatus, 1)
						.in(Product::getCategoryId, categoryIds)
						.orderByDesc(Product::getSales)
						.last("limit 8")
						.list();
			}
		}

		vo.setMessage(products.isEmpty() ? "暂未找到相关商品" : "为您找到以下相关商品");
		vo.setProducts(products.stream().map(this::toVO).toList());
		return vo;
	}

	private ProductVO toVO(Product p) {
		ProductVO vo = new ProductVO();
		vo.setId(p.getId());
		vo.setName(p.getName());
		vo.setPrice(p.getPrice());
		vo.setCoverUrl(p.getCoverUrl());
		vo.setStock(p.getStock());
		return vo;
	}
}
