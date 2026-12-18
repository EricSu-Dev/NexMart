package com.nex.nexmart.model.vo.home;

import com.nex.nexmart.model.vo.product.ProductVO;
import lombok.Data;

import java.util.List;

@Data
public class HomeVO {
	private List<ProductVO> hotSales = List.of();
	private List<ProductVO> newArrivals = List.of();
	private List<ProductVO> recommendations = List.of();
	private boolean personalizedRecommendations;
}
