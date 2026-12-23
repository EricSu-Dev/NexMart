package com.nex.nexmart.service.impl.home;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nex.nexmart.common.constant.HomeSectionStatusConstants;
import com.nex.nexmart.common.constant.HomeSectionTypeConstant;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.HomeRecommendationFeedbackMapper;
import com.nex.nexmart.mapper.base.HomeSectionMapper;
import com.nex.nexmart.model.dto.home.HomeSectionConfigDTO;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.home.HomeSection;
import com.nex.nexmart.model.entity.home.HomeSectionItem;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.model.vo.home.HomeSectionVO;
import com.nex.nexmart.model.vo.home.HomeVO;
import com.nex.nexmart.model.vo.product.ProductSpecVO;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.intf.CategoryService;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.home.HomeSectionItemService;
import com.nex.nexmart.service.intf.home.HomeSectionService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 首页商品模块配置服务实现
 */
@Service
@RequiredArgsConstructor
public class HomeSectionServiceImpl extends ServiceImpl<HomeSectionMapper, HomeSection> implements HomeSectionService {

	private final HomeSectionItemService homeSectionItemService;
	private final ProductService productService;
	private final CategoryService categoryService;
	private final ProductSpecService productSpecService;
	private final PromotionService promotionService;
	private final HomeRecommendationService recommendationService;
	private final HomeRecommendationFeedbackMapper recommendationFeedbackMapper;

	@Value("${nexmart.home.recommendation-price-feedback-threshold:5}")
	private int priceFeedbackThreshold = 5;

	private static final Recommendations EMPTY_RECOMMENDATIONS = new Recommendations(List.of(), Map.of());
	private static final RecommendationBasis MANUAL = new RecommendationBasis(RecommendationSource.MANUAL, List.of());

	@Override
	public List<HomeSectionVO> getAllSections() {
		List<HomeSection> sections = list();
		return sections.stream().map(s -> {
			HomeSectionVO vo = new HomeSectionVO();
			BeanUtils.copyProperties(s, vo);
			// 仅手动模式展示已配置商品
			if (s.getAutoMode() == 0) {
				vo.setItems(listManualItems(s.getSectionType()));
			}
			return vo;
		}).toList();
	}

	@Override
	public List<ProductVO> getItems(Integer type) {
		getSectionByTypeOrThrow(type);
		return listManualItems(type);
	}

	private List<ProductVO> listManualItems(Integer type) {
		List<HomeSectionItem> sectionItems = homeSectionItemService.lambdaQuery()
				.eq(HomeSectionItem::getSectionType, type)
				.orderByAsc(HomeSectionItem::getSort, HomeSectionItem::getId)
				.list();
		if (sectionItems.isEmpty()) {
			return List.of();
		}

		List<Long> productIds = sectionItems.stream()
				.map(HomeSectionItem::getProductId)
				.toList();
		List<Product> products = productService.lambdaQuery()
				.in(Product::getId, productIds)
				.list();
		if (products.isEmpty()) {
			return List.of();
		}

		Map<Long, ProductVO> productMap = toProductVOs(products).stream()
				.collect(Collectors.toMap(ProductVO::getId, product -> product));
		List<ProductVO> productVOs = new ArrayList<>();
		for (HomeSectionItem item : sectionItems) {
			ProductVO product = productMap.get(item.getProductId());
			if (product != null) {
				var vo = new ProductVO();
				BeanUtils.copyProperties(product, vo);
				vo.setItemId(item.getId());
				productVOs.add(vo);
			}
		}
		return productVOs;
	}

	@Override
	public void updateConfig(Integer type, HomeSectionConfigDTO dto) {
		HomeSection section = getSectionByTypeOrThrow(type);
		BeanUtils.copyProperties(dto, section);
		updateById(section);
	}

	@Override
	public void addItem(Integer type, Long productId) {
		Product product = productService.getById(productId);
		if (product == null) {
			throw new BusinessException("商品不存在");
		}
		HomeSectionItem exists = homeSectionItemService.lambdaQuery()
				.eq(HomeSectionItem::getSectionType, type)
				.eq(HomeSectionItem::getProductId, productId)
				.one();
		if (exists != null) {
			throw new BusinessException("该商品已添加");
		}

		HomeSectionItem lastItem = homeSectionItemService.lambdaQuery()
				.eq(HomeSectionItem::getSectionType, type)
				.orderByDesc(HomeSectionItem::getSort)
				.last("LIMIT 1")
				.one();
		int nextSort = lastItem == null ? 1 : lastItem.getSort() + 1;

		HomeSectionItem item = new HomeSectionItem();
		item.setSectionType(type);
		item.setProductId(productId);
		item.setSort(nextSort);
		homeSectionItemService.save(item);
	}

	@Override
	public void removeItem(Integer type, Long itemId) {
		HomeSectionItem item = homeSectionItemService.getById(itemId);
		if (item == null || !item.getSectionType().equals(type)) {
			throw new BusinessException("配置项不存在");
		}
		homeSectionItemService.removeById(itemId);
	}

	@Override
	public void updateSort(Integer type, List<HomeSectionItem> items) {
		getSectionByTypeOrThrow(type);
		homeSectionItemService.updateBatchById(items);
	}

	//用户端
	@Override
	@Transactional(readOnly = true)
	public HomeVO getHome(Long userId) {
		HomeVO vo = new HomeVO();
		List<HomeSection> sections = lambdaQuery()
				.eq(HomeSection::getStatus, HomeSectionStatusConstants.ENABLED)
				.list();
		for (HomeSection section : sections) {
			if (section.getSectionType() == HomeSectionTypeConstant.RECOMMENDATION) {
				Recommendations recommendations = buildRecommendations(section, userId);
				vo.setRecommendations(recommendations.items());
				vo.setPersonalizedRecommendations(recommendations.personalized());
				continue;
			}

			List<ProductVO> items = section.getAutoMode() == 0 ? listVisibleManualItems(section) : listAutoModeItems(section);
			switch (section.getSectionType()) {
				case HomeSectionTypeConstant.HOT_SALE -> vo.setHotSales(items);
				case HomeSectionTypeConstant.NEW_ARRIVAL -> vo.setNewArrivals(items);
				default -> {
				}
			}
		}
		return vo;
	}

	@Override
	@Transactional(readOnly = true)
	public Recommendations getRecommendations(Long userId) {
		HomeSection section = lambdaQuery()
				.eq(HomeSection::getSectionType, HomeSectionTypeConstant.RECOMMENDATION)
				.eq(HomeSection::getStatus, HomeSectionStatusConstants.ENABLED)
				.one();
		return section == null ? EMPTY_RECOMMENDATIONS
				: buildRecommendations(section, userId);
	}

	@Override
	public void submitRecommendationFeedback(Long userId, Long productId, RecommendationFeedbackReason reason) {
		boolean existing = recommendationFeedbackMapper.exists(userId, productId);
		if (!existing && getRecommendations(userId).items().stream().noneMatch(product -> productId.equals(product.getId()))) {
			throw new BusinessException("该商品已不在当前推荐列表中，请刷新首页");
		}
		recommendationFeedbackMapper.save(userId, productId, reason.name());
	}

	private Recommendations buildRecommendations(HomeSection section, Long userId) {
		int limit = Optional.ofNullable(section.getAutoLimit()).orElse(0);
		if (section.getAutoMode() != 0 && limit <= 0) return EMPTY_RECOMMENDATIONS;
		var restrictions = recommendationService.restrictions(userId, Math.max(2, priceFeedbackThreshold));
		if (section.getAutoMode() == 0) {
			List<ProductVO> visible = listVisibleManualItems(section).stream()
					.filter(product -> !restrictions.excluded().contains(product.getId())).toList();
			return new Recommendations(visible, visible.stream()
					.collect(Collectors.toMap(ProductVO::getId, product -> MANUAL, (first, duplicate) -> first)));
		}
		var selected = recommendationService.select(userId, limit, restrictions);
		if (selected.isEmpty()) return EMPTY_RECOMMENDATIONS;
		var ids = selected.stream().map(HomeRecommendationService.Selection::id).toList();
		var rows = productService.lambdaQuery().in(Product::getId, ids)
				.eq(Product::getStatus, ProductStatusConstant.LISTED)
				.gt(Product::getStock, 0).list();
		var byId = toProductVOs(rows).stream().collect(Collectors.toMap(ProductVO::getId, product -> product));
		var products = new ArrayList<ProductVO>();
		var bases = new HashMap<Long, RecommendationBasis>();
		for (var item : selected) {
			ProductVO product = byId.get(item.id());
			if (product != null) {
				product.setAvgRating(item.avgRating());
				product.setReviewCount(item.reviewCount());
				products.add(product);
				bases.put(item.id(), item.basis());
			}
		}
		return new Recommendations(List.copyOf(products), Map.copyOf(bases));
	}

	private List<ProductVO> listVisibleManualItems(HomeSection section) {
		return listManualItems(section.getSectionType()).stream()
				.filter(product -> ProductStatusConstant.LISTED.equals(product.getStatus())
						&& product.getStock() != null && product.getStock() > 0)
				.toList();
	}

	private List<ProductVO> listAutoModeItems(HomeSection section) {
		int autoLimit = Optional.ofNullable(section.getAutoLimit()).orElse(0);
		if (autoLimit <= 0) {
			return List.of();
		}

		var query = productService.lambdaQuery().eq(Product::getStatus, ProductStatusConstant.LISTED).gt(Product::getStock, 0);
		if (section.getSectionType() == HomeSectionTypeConstant.NEW_ARRIVAL) query.orderByDesc(Product::getCreatedAt, Product::getId);
		else query.orderByDesc(Product::getSales, Product::getId);
		return toProductVOs(query.last("LIMIT " + autoLimit).list());
	}

	private HomeSection getSectionByTypeOrThrow(Integer type) {
		HomeSection section = lambdaQuery()
				.eq(HomeSection::getSectionType, type)
				.one();
		if (section == null) {
			throw new BusinessException("模块不存在");
		}
		return section;
	}

	private List<ProductVO> toProductVOs(List<Product> products) {
		if (products.isEmpty()) {
			return List.of();
		}

		List<Long> categoryIds = products.stream().map(Product::getCategoryId).distinct().toList();
		Map<Long, String> categoryMap = categoryService.getCategoryNameMap(categoryIds);

		List<Long> hasSpecProductIds = products.stream()
				.filter(s -> Integer.valueOf(1).equals(s.getHasSpec()))
				.map(Product::getId)
				.toList();
		Map<Long, List<ProductSpecVO>> specVOListMap = hasSpecProductIds.isEmpty()
				? Map.of()
				: productSpecService.lambdaQuery()
				.in(ProductSpec::getProductId, hasSpecProductIds)
				.orderByAsc(ProductSpec::getSort)
				.list()
				.stream()
				.collect(Collectors.groupingBy(
						ProductSpec::getProductId,
						Collectors.mapping(s -> {
							ProductSpecVO vo = new ProductSpecVO();
							BeanUtils.copyProperties(s, vo);
							return vo;
						}, Collectors.toList())
				));

		List<Long> productIds = products.stream().map(Product::getId).toList();
		List<Promotion> promotions = promotionService.getActivePromotionList(productIds, categoryIds);

		return products.stream().map(product -> {
			ProductVO vo = new ProductVO();
			BeanUtils.copyProperties(product, vo);
			vo.setId(product.getId());
			vo.setCategoryName(categoryMap.get(product.getCategoryId()));
			if (Integer.valueOf(1).equals(product.getHasSpec())) {
				vo.setProductSpecList(specVOListMap.get(product.getId()));
			}
			Promotion best = promotionService.findBestPromotion(product, promotions);
			if (best != null) {
				vo.setPromotionName(best.getName());
				vo.setDiscountedPrice(promotionService.calcDiscountedPrice(product.getPrice(), best));
			}
			return vo;
		}).toList();
	}
}
