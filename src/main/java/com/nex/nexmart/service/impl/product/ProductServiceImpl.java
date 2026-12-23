package com.nex.nexmart.service.impl.product;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import com.nex.nexmart.common.constant.OrderStatusConstants;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.model.dto.product.ProductDTO;
import com.nex.nexmart.model.dto.product.ProductSpecDTO;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.model.entity.Promotion;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.model.vo.product.ProductSpecVO;
import com.nex.nexmart.model.vo.product.ProductVO;
import com.nex.nexmart.service.intf.CategoryService;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 商品服务实现
 */
@Service
@RequiredArgsConstructor
public class ProductServiceImpl extends ServiceImpl<ProductMapper, Product> implements ProductService {

	private final CategoryService categoryService;
	private  final ProductSpecService productSpecService;
	private  final PromotionService promotionService;
	private final StringRedisTemplate stringRedisTemplate;
	private final OrderItemMapper orderItemMapper;
	private final SeckillItemMapper seckillItemMapper;

	private static final String STOCK_CHANGED = "商品库存或规格已发生变化，请刷新后重新编辑。";
	private static final String HOME_MANUAL_SECTION_KEY_PREFIX = "NexMart:home:section:manual:";
	private static final String HOME_AUTO_SECTION_KEY_PREFIX = "NexMart:home:section:auto:";

	@Override
	public PageResult<ProductVO> pageProducts(long current, long size, String keyword, Long categoryId,
	                                          Integer status, BigDecimal minPrice, BigDecimal maxPrice,
	                                          String sortBy, String sortOrder, Integer role, boolean inStock) {
		LambdaQueryChainWrapper<Product> wrapper = lambdaQuery()
				.like(StringUtils.hasText(keyword), Product::getName, keyword)
				.eq(categoryId != null, Product::getCategoryId, categoryId)
				.ge(minPrice != null, Product::getPrice, minPrice)
				.le(maxPrice != null, Product::getPrice, maxPrice)
				.gt(inStock, Product::getStock, 0);

		if (Objects.equals(role, UserRoleConstants.ROLE_USER)) {
			// 用户端只能看上架商品
			wrapper.eq(Product::getStatus, ProductStatusConstant.LISTED);
		} else {
			wrapper.eq(status != null, Product::getStatus, status);
		}

		applySort(wrapper, sortBy, sortOrder, role);

		Page<Product> page = wrapper.page(new Page<>(current, size));
		List<ProductVO> voList = convertToVOList(page.getRecords());
		return PageResult.of(voList, page.getTotal(), page.getCurrent(), page.getSize());
	}

	@Override
	@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
	public PageResult<ProductVO> pageProductsByPromotionPrice(long current, long size, String keyword, Long categoryId,
	                                                          BigDecimal minPrice, BigDecimal maxPrice,
	                                                          String sortBy, String sortOrder, boolean inStock) {
		if (current < 1 || size < 1 || size > 100) throw new BusinessException("页码须为正数，每页商品数须在 1 到 100 之间");
		String requestedSort = StringUtils.hasText(sortBy) ? sortBy : null;
		String sort = "price".equals(requestedSort) || "sales".equals(requestedSort)
				|| "time".equals(requestedSort) || "created_at".equals(requestedSort) ? requestedSort : null;
		boolean ascending = sort != null && "asc".equalsIgnoreCase(sortOrder);
		var search = new ProductMapper.PromotionPriceSearch(StringUtils.hasText(keyword) ? keyword : null,
				categoryId, minPrice, maxPrice, sort, ascending, inStock, LocalDateTime.now(), false);
		return baseMapper.pageByPromotionPrice(search, current, size);
	}

	private void applySort(LambdaQueryChainWrapper<Product> wrapper,
	                       String sortBy, String sortOrder, Integer role) {
		// 默认降序
		boolean isAsc = "asc".equalsIgnoreCase(sortOrder);

		if (Objects.equals(role, UserRoleConstants.ROLE_USER)) {
			// 用户端：支持按上架时间、销量、价格排序；未指定排序时默认按销量降序
			String sort = sortBy == null ? "" : sortBy;
			switch (sort) {
				case "sales":
					wrapper.orderBy(true, isAsc, Product::getSales);
					break;
				case "price":
					wrapper.orderBy(true, isAsc, Product::getPrice);
					break;
				case "time":
				case "created_at":
					wrapper.orderBy(true, isAsc, Product::getCreatedAt);
					break;
				default:
					wrapper.orderByDesc(Product::getSales);
					isAsc = false;
					break;
			}
		} else {
			// 管理端：支持按ID、价格、库存、时间、销量排序
			switch (sortBy == null ? "" : sortBy) {
				case "id":
					wrapper.orderBy(true, isAsc, Product::getId);
					return;
				case "price":
					wrapper.orderBy(true, isAsc, Product::getPrice);
					break;
				case "stock":
					wrapper.orderBy(true, isAsc, Product::getStock);
					break;
				case "sales":
					wrapper.orderBy(true, isAsc, Product::getSales);
					break;
				case "time":
				default:
					// 默认按时间
					wrapper.orderBy(true, isAsc, Product::getCreatedAt);
					break;
			}
		}
		wrapper.orderBy(true, isAsc, Product::getId);
	}

	@Override
	@Transactional(readOnly = true)
	public ProductVO getProductDetail(Long id) {
		Product product = getById(id);
		if (product == null) {
			throw new BusinessException("商品不存在");
		}
		ProductVO productVO = convertToVO(product);
		productVO.setOriginalStock(product.getStock());
		if (product.getHasSpec() == 1) {
			List<ProductSpec> list =
					productSpecService.lambdaQuery()
							.eq(ProductSpec::getProductId, id)
							//按 sort 字段排序返回，不然规格顺序可能每次不一样
							.orderByAsc(ProductSpec::getSort)
							.list();
			productVO.setProductSpecList(convertToSpecVOList(list));
			// 兼容历史库存不一致的详情展示，读取时不回写库存。
			productVO.setStock(list.stream().mapToInt(ProductSpec::getStock).sum());
		}
		return productVO;
	}

	@Transactional
	@Override
	public void addProduct(@Valid ProductDTO dto) {
		Product product = prepareProduct(dto, null);
		List<ProductSpec> specs = prepareSpecs(dto, Map.of());
		if (!save(product)) throw new BusinessException("商品新增失败");
		saveNewSpecs(product.getId(), specs);
		clearHomeSectionAllCache();
	}

	@Transactional
	@Override
	public void updateProduct(Long id, @Valid ProductDTO dto) {
		// 同一商品的编辑先串行化，再读取原规格，避免两次编辑同时应用不同的规格清单。
		Product current = getBaseMapper().selectOne(new LambdaQueryWrapper<Product>()
				.eq(Product::getId, id).last("FOR UPDATE"));
		if (current == null) throw new BusinessException("商品不存在");

		Map<Long, ProductSpec> oldSpecs = productSpecService.list(new LambdaQueryWrapper<ProductSpec>()
						.eq(ProductSpec::getProductId, id))
				.stream().collect(Collectors.toMap(ProductSpec::getId, spec -> spec));
		validateStockSnapshot(dto, current, oldSpecs);
		Product product = prepareProduct(dto, current);
		List<ProductSpec> specs = prepareSpecs(dto, oldSpecs);
		List<ProductSpec> added = new ArrayList<>();
		List<ProductSpec> changed = new ArrayList<>();
		Set<String> affectedNames = new LinkedHashSet<>();
		for (ProductSpec spec : specs) {
			if (spec.getId() == null) {
				added.add(spec);
				continue;
			}
			ProductSpec old = oldSpecs.remove(spec.getId());
			if (!Objects.equals(old.getSpecName(), spec.getSpecName())) affectedNames.add(old.getSpecName());
			if (!Objects.equals(old.getSpecName(), spec.getSpecName()) || !Objects.equals(old.getStock(), spec.getStock())
					|| !Objects.equals(old.getSort(), spec.getSort())) {
				spec.setProductId(id);
				changed.add(spec);
			}
		}

		boolean enablingSpecs = !Objects.equals(current.getHasSpec(), 1) && Objects.equals(product.getHasSpec(), 1);
		if (!Objects.equals(current.getHasSpec(), product.getHasSpec())) ensureNoReservedSeckillItem(id, List.of());
		else if (!oldSpecs.isEmpty()) ensureNoReservedSeckillItem(id, oldSpecs.keySet());

		// 取消待付款订单按下单时的规格名恢复库存。切换到多规格或移除旧规格名时，先检查这些订单。
		oldSpecs.values().forEach(spec -> affectedNames.add(spec.getSpecName()));
		if (Objects.equals(product.getHasSpec(), 1) && (enablingSpecs || !affectedNames.isEmpty())
				&& orderItemMapper.selectPendingStockRestoreItem(id, OrderStatusConstants.PENDING_PAYMENT,
						enablingSpecs ? List.of() : List.copyOf(affectedNames)) != null) {
			throw new BusinessException("该商品有待付款订单需要按原规格恢复库存，请待订单支付或取消后再调整规格");
		}

		product.setId(id);
		if (!updateById(product)) throw new BusinessException("商品更新失败");
		if (!changed.isEmpty() && !productSpecService.updateBatchById(changed)) {
			throw new BusinessException("商品规格更新失败");
		}
		if (!oldSpecs.isEmpty() && !productSpecService.removeByIds(oldSpecs.keySet())) {
			throw new BusinessException("商品规格删除失败");
		}
		saveNewSpecs(id, added);
		clearHomeSectionAllCache();
	}

	private void validateStockSnapshot(ProductDTO dto, Product current, Map<Long, ProductSpec> oldSpecs) {
		if (dto.getOriginalStock() == null || !dto.getOriginalStock().equals(current.getStock())) {
			throw new BusinessException(STOCK_CHANGED);
		}

		var snapshot = dto.getOriginalSpecStocks();
		if (snapshot == null && (Objects.equals(current.getHasSpec(), 1) || !oldSpecs.isEmpty())) {
			throw new BusinessException(STOCK_CHANGED);
		}
		Map<Long, Integer> original = new HashMap<>();
		if (snapshot != null) {
			for (var spec : snapshot) {
				if (spec == null || spec.id() == null || spec.stock() == null || spec.stock() < 0
						|| original.putIfAbsent(spec.id(), spec.stock()) != null) throw new BusinessException(STOCK_CHANGED);
			}
		}
		if (!original.keySet().equals(oldSpecs.keySet()) || oldSpecs.values().stream()
				.anyMatch(spec -> !Objects.equals(original.get(spec.getId()), spec.getStock()))) {
			throw new BusinessException(STOCK_CHANGED);
		}
		if (dto.getProductSpecList() != null) {
			for (ProductSpecDTO spec : dto.getProductSpecList()) {
				if (spec != null && spec.getId() != null && spec.getOriginalStock() != null
						&& !Objects.equals(spec.getOriginalStock(), original.get(spec.getId()))) {
					throw new BusinessException("规格原始库存与快照不一致，请刷新后重新编辑。");
				}
			}
		}
	}

	private Product prepareProduct(ProductDTO dto, Product current) {
		if (categoryService.getById(dto.getCategoryId()) == null) throw new BusinessException("分类不存在");
		int hasSpec = Objects.requireNonNullElse(dto.getHasSpec(), 0);
		if (hasSpec != 0 && hasSpec != 1) throw new BusinessException("商品规格模式无效");
		if (dto.getStock() != null && dto.getStock() < 0) throw new BusinessException("库存不能为负数");
		Integer requestedStatus = dto.getStatus();
		if (requestedStatus != null && !Set.of(ProductStatusConstant.UNLISTED, ProductStatusConstant.LISTED,
				ProductStatusConstant.SOLD_OUT).contains(requestedStatus)) throw new BusinessException("商品状态无效");

		Integer stock = dto.getStock();
		if (hasSpec == 1) {
			if (dto.getProductSpecList() == null || dto.getProductSpecList().isEmpty()) {
				throw new BusinessException("开启规格后至少需要一个规格");
			}
			long total = 0;
			for (ProductSpecDTO spec : dto.getProductSpecList()) {
				if (spec == null || !StringUtils.hasText(spec.getSpecName())) throw new BusinessException("规格名称不能为空");
				if (spec.getStock() == null || spec.getStock() < 0) throw new BusinessException("规格库存必须是非负整数");
				total += spec.getStock();
			}
			if (total > Integer.MAX_VALUE) throw new BusinessException("规格总库存超出允许范围");
			stock = (int) total;
		}
		if (stock == null) throw new BusinessException("库存不能为空");

		Integer effectiveStatus = requestedStatus != null || current == null ? requestedStatus : current.getStatus();
		Product product = new Product();
		BeanUtils.copyProperties(dto, product);
		product.setHasSpec(hasSpec);
		product.setStock(stock);
		product.setStatus(ProductStatusConstant.UNLISTED.equals(effectiveStatus) ? ProductStatusConstant.UNLISTED
				: stock == 0 ? ProductStatusConstant.SOLD_OUT : ProductStatusConstant.LISTED);
		return product;
	}

	private List<ProductSpec> prepareSpecs(ProductDTO dto, Map<Long, ProductSpec> oldSpecs) {
		if (dto.getProductSpecList() == null) return List.of();
		boolean hasSpec = Objects.equals(dto.getHasSpec(), 1);
		Set<Long> seen = new HashSet<>();
		List<ProductSpec> specs = new ArrayList<>();
		for (ProductSpecDTO input : dto.getProductSpecList()) {
			if (input == null) throw new BusinessException("商品规格不能为空");
			Long specId = input.getId();
			if (specId != null) {
				if (!oldSpecs.containsKey(specId)) throw new BusinessException("规格不存在或不属于当前商品");
				if (!seen.add(specId)) throw new BusinessException("不能重复提交相同的规格ID");
			}
			if (!hasSpec) continue;
			ProductSpec spec = new ProductSpec();
			spec.setId(specId);
			spec.setSpecName(input.getSpecName().strip());
			int sort = Objects.requireNonNullElse(input.getSort(), 0);
			if (sort < 0 || sort > 127) throw new BusinessException("规格排序必须在0～127之间");
			spec.setSort(sort);
			spec.setStock(input.getStock());
			specs.add(spec);
		}
		if (specs.size() > 1 && productSpecService.hasDuplicateSpecNames(specs.stream().map(ProductSpec::getSpecName).toList())) {
			throw new BusinessException("同一商品的规格名称不能重复");
		}
		return specs;
	}

	private void saveNewSpecs(Long productId, List<ProductSpec> specs) {
		if (specs.isEmpty()) return;
		specs.forEach(spec -> spec.setProductId(productId));
		if (!productSpecService.saveBatch(specs)) throw new BusinessException("商品规格新增失败");
	}

	@Override
	@Transactional
	public void deleteProduct(Long id) {
		// 当前读并锁住商品行，与普通订单的库存扣减串行化。
		if (baseMapper.selectOne(new LambdaQueryWrapper<Product>()
				.eq(Product::getId, id).last("FOR UPDATE")) == null) {
			throw new BusinessException("商品不存在");
		}
		// 新订单须等待商品锁，不锁订单行，避免与先锁订单的取消流程互相等待。
		if (orderItemMapper.selectUnfinishedOrderItem(id, OrderStatusConstants.PENDING_PAYMENT,
				OrderStatusConstants.PENDING_DELIVERY, OrderStatusConstants.PENDING_RECEIPT) != null) {
			throw new BusinessException("该商品存在未完成订单，暂不能删除，请先下架");
		}
		ensureNoReservedSeckillItem(id, List.of());
		removeById(id);
		productSpecService.remove(new LambdaQueryWrapper<ProductSpec>().eq(ProductSpec::getProductId, id));
		clearHomeSectionAllCache();
	}

	private void ensureNoReservedSeckillItem(Long productId, Collection<Long> deletedSpecIds) {
		if (seckillItemMapper.selectReservedProductItem(productId, deletedSpecIds) != null) {
			throw new BusinessException("当前商品规格已绑定秒杀活动，请先解除活动绑定后再删除。");
		}
	}

	@Override
	public void updateProductStatus(Long id, Integer status) {
		boolean listing = ProductStatusConstant.LISTED.equals(status);
		if (!listing && !ProductStatusConstant.UNLISTED.equals(status)) throw new BusinessException("商品状态无效");
		if (getById(id) == null) throw new BusinessException("商品不存在");
		boolean updated = lambdaUpdate().eq(Product::getId, id)
				.gt(listing, Product::getStock, 0)
				.apply(listing, "(has_spec = 0 OR EXISTS (SELECT 1 FROM product_spec s WHERE s.product_id = product.id AND s.stock > 0))")
				.set(Product::getStatus, status).update();
		if (!updated) throw new BusinessException(listing ? "商品库存不足，请先补充库存后再上架" : "商品状态更新失败");
		clearHomeSectionAllCache();
	}

	private List<ProductVO> convertToVOList(List<Product> products) {
		if (products.isEmpty()) {
			return List.of();
		}

		// 分类名批量查询（已有）
		List<Long> categoryIds = products.stream()
				.map(Product::getCategoryId).distinct().collect(Collectors.toList());
		Map<Long, String> categoryMap = categoryService.getCategoryNameMap(categoryIds);

		// 一次性查出所有当前生效的活动
		List<Long> productIds = products.stream()
				.map(Product::getId).collect(Collectors.toList());

		List<Promotion> activePromotions = promotionService.getActivePromotionList(productIds, categoryIds);

		return products.stream().map(p -> {
			ProductVO vo = new ProductVO();
			BeanUtils.copyProperties(p, vo);
			vo.setCategoryName(categoryMap.getOrDefault(p.getCategoryId(), ""));

			Promotion best = promotionService.findBestPromotion(p, activePromotions);
			if (best != null) {
				vo.setPromotionName(best.getName());
				vo.setDiscountedPrice(promotionService.calcDiscountedPrice(p.getPrice(), best));
			}
			return vo;
		}).collect(Collectors.toList());
	}

	private ProductVO convertToVO(Product product) {
		ProductVO vo = new ProductVO();
		BeanUtils.copyProperties(product, vo);
		Category category = categoryService.getById(product.getCategoryId());
		if (category != null) {
			vo.setCategoryName(category.getName());
		}
		Promotion activePromotion = promotionService.getActivePromotion(product.getId(), product.getCategoryId(),product.getPrice());
		vo.setPromotionName(activePromotion != null ? activePromotion.getName() : null);
		BigDecimal bigDecimal = promotionService.calcDiscountedPrice(product.getPrice(), activePromotion);
		vo.setDiscountedPrice(bigDecimal);
		return vo;
	}

	private List<ProductSpecVO> convertToSpecVOList(List<ProductSpec> list) {
		if (list.isEmpty()) {
			return List.of();
		}
		List<ProductSpecVO> voList = new ArrayList<>();
		for(ProductSpec productSpec: list){
			ProductSpecVO vo = new ProductSpecVO();
			BeanUtils.copyProperties(productSpec, vo);
			voList.add(vo);
		}
		return voList;
	}

	@Override
	public List<Long> extractCategoryIds(List<Product> products) {
		return products.stream().map(Product::getCategoryId).toList();
	}

	public void clearHomeSectionAllCache(){
		List<String> keys = new ArrayList<>();
		for (int i = 1; i <= 3; i++) {
			keys.add(HOME_MANUAL_SECTION_KEY_PREFIX + i);
			keys.add(HOME_AUTO_SECTION_KEY_PREFIX + i);
		}
		stringRedisTemplate.delete(keys);
	}
}
