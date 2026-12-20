package com.nex.nexmart.service.impl.product;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import jakarta.validation.Validation;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.mapper.base.CartItemMapper;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.ProductSpecMapper;
import com.nex.nexmart.model.dto.product.ProductDTO;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.model.entity.CartItem;
import com.nex.nexmart.model.vo.CartVO;
import com.nex.nexmart.service.impl.CartItemServiceImpl;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.service.intf.CategoryService;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.Serializable;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ProductEditingRegressionTest {
	@BeforeAll
	static void mapping() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "specs"), ProductSpec.class);
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "products"), Product.class);
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "cart"), CartItem.class);
	}

	@Test
	void createUsesEffectiveStockAndPreservesDeliberateUnlisting() throws Exception {
		var f = new Fixture();
		f.service.addProduct(dto(0, 1, 1, spec(null, "蓝色", 8)));
		assertStockAndStatus(f, 8, 1);
		f.service.addProduct(dto(99, 1, 1, spec(null, "蓝色", 0)));
		assertStockAndStatus(f, 0, 2);
		f.service.addProduct(dto(99, 0, 1, spec(null, "蓝色", 0)));
		assertStockAndStatus(f, 0, 0);
	}

	@Test
	void editKeepsOriginalSpecIdAndOnlyAppliesTheRequestedChanges() throws Exception {
		var f = new Fixture();
		f.prepare(1, 101L, 102L);
		f.update(dto(99, 1, 1, spec(101L, "原规格", 4), spec(102L, "第二规格", 2)));
		assertEquals(Set.of(101L, 102L), f.rows.keySet());
		assertEquals("新商品名", f.product.getName());
		assertEquals(new BigDecimal("10.25"), f.product.getPrice());
		assertEquals(List.of(101L, 102L), f.service.getProductDetail(10L).getProductSpecList().stream().map(vo -> vo.getId()).toList());
		f.update(dto(0, 1, 1, spec(101L, "改名", 3), spec(null, "新增", 2)));
		assertEquals(Set.of(101L, 200L), f.rows.keySet());
		assertEquals("改名", f.rows.get(101L).getSpecName());
		assertStockAndStatus(f, 5, 1);
	}

	@Test
	void invalidSpecIdsAndInventoryNeverReachWrites() throws Exception {
		var f = new Fixture();
		f.prepare(1, 101L);
		for (var invalid : List.of(dto(0, 1, 1, spec(900L, "其他商品", 2)),
				dto(0, 1, 1, spec(101L, "一", 2), spec(101L, "二", 2)),
				dto(0, 1, 1, spec(101L, "负库存", -1)), dto(-1, 1, 0), dto(0, 1, 0, spec(900L, "其他商品", 2)))) {
			assertThrows(BusinessException.class, () -> f.update(invalid));
		}
		assertEquals(0, f.writes);
	}

	@Test
	void editRestocksSoldOutButKeepsUnlistedUnlistedAndSupportsModeChanges() throws Exception {
		var f = new Fixture();
		f.prepare(2, 101L);
		f.update(dto(null, 2, 1, spec(101L, "原规格", 5)));
		assertStockAndStatus(f, 5, 1);
		f.update(dto(100, 0, 1, spec(101L, "原规格", 0)));
		assertStockAndStatus(f, 0, 0);
		f.update(dto(3, null, 0));
		assertStockAndStatus(f, 3, 0);
		assertTrue(f.rows.isEmpty());
		f.update(dto(null, null, 1, spec(null, "新模式", 4)));
		assertStockAndStatus(f, 4, 0);
		assertEquals(Set.of(200L), f.rows.keySet());
	}

	@Test
	void cartKeepsOriginalSpecAfterEditAndFlagsRemovedOrNewlyRequiredSpec() throws Exception {
		var f = new Fixture();
		f.prepare(1, 101L, 102L);
		f.update(dto(0, 1, 1, spec(101L, "改名后", 5)));
		CartVO kept = f.cart(101L);
		assertEquals(101L, kept.getSpecId());
		assertEquals("改名后", kept.getSpecName());
		assertEquals(5, kept.getSpecStock());
		assertEquals(new BigDecimal("10.25"), kept.getPrice());
		assertFalse(kept.getSpecMissing());
		assertTrue(f.cart(102L).getSpecMissing());
		assertTrue(f.cart(null).getSpecMissing());

		f.update(dto(5, 1, 0));
		assertTrue(f.cart(101L).getSpecMissing());
		assertNull(f.cart(null).getSpecId());
	}

	@Test
	void pendingStockRestoreSafeguardsOldNamesBeforeWriting() throws Exception {
		var f = new Fixture();
		f.prepare(1, 101L, 102L);
		f.pending = true;
		assertThrows(BusinessException.class, () -> f.update(dto(0, 1, 1, spec(101L, "改名后", 5))));
		assertEquals(List.of("原规格"), f.pendingNames);
		assertEquals(0, f.writes);
		f.product.setHasSpec(0);
		assertThrows(BusinessException.class, () -> f.update(dto(0, 1, 1, spec(null, "新增", 5))));
		assertTrue(f.pendingNames.isEmpty());
		assertEquals(0, f.writes);
	}

	@Test
	void pendingStockRestoreLookupBindsOwnedProductAndAffectedNames() {
		var configuration = new MybatisConfiguration();
		configuration.addMapper(OrderItemMapper.class);
		var statement = configuration.getMappedStatement(OrderItemMapper.class.getName() + ".selectPendingStockRestoreItem");
		var allSpecs = statement.getBoundSql(Map.of("productId", 10L, "pendingPayment", 1, "specNames", List.of()));
		var renamed = statement.getBoundSql(Map.of("productId", 10L, "pendingPayment", 1, "specNames", List.of("黑色", "白色")));
		assertTrue(allSpecs.getSql().contains("item.product_id = ?"));
		assertTrue(allSpecs.getSql().contains("orders.seckill_item_id IS NULL"));
		assertFalse(allSpecs.getSql().contains("item.spec_name IN"));
		assertTrue(renamed.getSql().contains("item.spec_name IN"));
		assertEquals(4, renamed.getParameterMappings().size());
	}

	@Test
	void missingEditSnapshotCannotOverwriteStock() throws Exception {
		var f = new Fixture();
		f.prepare(0);
		f.product.setHasSpec(0);
		f.product.setStock(0);
		assertThrows(BusinessException.class, () -> f.service.updateProduct(10L, dto(1, 0, 0)));
		assertEquals(0, f.writes);
	}

	@Test
	void createRejectsSameSpecNameIgnoringCaseAndOuterWhitespace() throws Exception {
		var f = new Fixture();
		assertThrows(BusinessException.class, () -> f.service.addProduct(dto(0, 1, 1,
				spec(null, " Black ", 1), spec(null, "black", 1))));
		assertEquals(0, f.writes);
	}

	@Test
	void detectsChangedStockAndChangedSpecSetBeforeAnyWrite() throws Exception {
		var f = new Fixture();
		f.prepare(1, 101L, 102L);
		f.product.setStock(12);
		f.rows.get(101L).setStock(5);
		f.rows.get(102L).setStock(7);
		var edit = f.snapshot(dto(15, 1, 1, spec(101L, "原规格", 8), spec(102L, "第二规格", 7)));

		f.product.setStock(11);
		assertThrows(BusinessException.class, () -> f.service.updateProduct(10L, edit));
		f.product.setStock(12);
		f.rows.get(101L).setStock(4);
		f.rows.get(102L).setStock(8);
		assertThrows(BusinessException.class, () -> f.service.updateProduct(10L, edit));
		f.rows.get(101L).setStock(5);
		f.rows.get(102L).setStock(7);
		var removed = f.rows.remove(102L);
		assertThrows(BusinessException.class, () -> f.service.updateProduct(10L, edit));
		f.rows.put(102L, removed);
		var added = new ProductSpec();
		added.setId(103L);
		added.setStock(0);
		f.rows.put(103L, added);
		assertThrows(BusinessException.class, () -> f.service.updateProduct(10L, edit));
		f.rows.remove(103L);
		edit.getProductSpecList().getFirst().setOriginalStock(99);
		assertThrows(BusinessException.class, () -> f.service.updateProduct(10L, edit));
		assertEquals(0, f.writes);

		edit.getProductSpecList().getFirst().setOriginalStock(5);
		f.service.updateProduct(10L, edit);
		assertStockAndStatus(f, 15, 1);
		assertEquals("新商品名", f.product.getName());
	}

	@Test
	void editRejectsDuplicateNamesAndSortValidationCascades() throws Exception {
		var f = new Fixture();
		f.prepare(1, 101L);
		assertThrows(BusinessException.class, () -> f.update(dto(null, 1, 1, spec(101L, " WHITE ", 3), spec(null, "white", 2))));
		assertEquals(0, f.writes);

		try (var factory = Validation.buildDefaultValidatorFactory()) {
			var validator = factory.getValidator();
			for (int sort : List.of(-1, 0, 127, 128)) {
				var input = dto(null, 1, 1, spec(null, "白色", 1));
				input.getProductSpecList().getFirst().setSort(sort);
				var violations = validator.validate(input);
				if (sort < 0 || sort > 127) {
					assertTrue(violations.stream().anyMatch(v -> v.getPropertyPath().toString().contains("productSpecList")
							&& v.getMessage().contains("0～127")));
					assertThrows(BusinessException.class, () -> f.service.addProduct(input));
				} else {
					assertTrue(violations.isEmpty());
					f.service.addProduct(input);
				}
			}
		}
	}

	@Test
	void quickListingChecksActualStockInTheUpdate() {
		var f = new Fixture();
		f.prepare(0, 101L);
		assertThrows(BusinessException.class, () -> f.service.updateProductStatus(10L, 1));
		f.product.setStock(3);
		assertThrows(BusinessException.class, () -> f.service.updateProductStatus(10L, 1));
		f.rows.get(101L).setStock(3);
		f.service.updateProductStatus(10L, 1);
		assertEquals(1, f.product.getStatus());
		f.product.setStock(0);
		f.service.updateProductStatus(10L, 0);
		assertEquals(0, f.product.getStatus());
	}

	@Test
	void refusesDeletingOrDisablingReservedSpecsButAllowsOtherEdits() throws Exception {
		var f = new Fixture();
		f.prepare(1, 101L, 102L);
		f.reservedSpecs = Set.of(101L);
		for (var edit : List.of(dto(0, 1, 1, spec(102L, "白色", 2)), dto(0, 1, 0))) {
			assertTrue(assertThrows(BusinessException.class, () -> f.update(edit)).getMessage().contains("先解除活动绑定"));
		}
		assertEquals(0, f.writes);
		f.update(dto(0, 1, 1, spec(101L, "原规格", 1), spec(102L, "白色", 2)));
		assertStockAndStatus(f, 3, 1);
	}

	@Test
	void duplicateCheckUsesSameCollationAsStoredSpecName() {
		var cfg = new MybatisConfiguration();
		cfg.addMapper(ProductSpecMapper.class);
		var statement = cfg.getMappedStatement(ProductSpecMapper.class.getName() + ".countDistinctSpecNames");
		var sql = statement.getBoundSql(Map.of("names", List.of("Black", "black")));
		assertTrue(sql.getSql().contains("COUNT(DISTINCT"));
		assertTrue(sql.getSql().contains("COLLATE utf8mb4_0900_ai_ci"));
		assertEquals(2, sql.getParameterMappings().size());
	}

	private static ProductDTO dto(Integer stock, Integer status, int hasSpec, String... specs) throws Exception {
		String json = """
				{"categoryId":2,"name":"新商品名","price":10.25,"stock":%s,"status":%s,"hasSpec":%d,"productSpecList":[%s]}
				""".formatted(stock, status, hasSpec, String.join(",", specs));
		return new ObjectMapper().readValue(json, ProductDTO.class);
	}

	private static String spec(Long id, String name, int stock) {
		return """
				{"id":%s,"specName":"%s","sort":0,"stock":%d}
				""".formatted(id, name, stock);
	}

	private static void assertStockAndStatus(Fixture fixture, int stock, int status) {
		assertEquals(stock, fixture.product.getStock());
		assertEquals(status, fixture.product.getStatus());
	}

	private static class Fixture {
		final Map<Long, ProductSpec> rows = new LinkedHashMap<>();
		Product product;
		int writes;
		boolean pending;
		Set<Long> reservedSpecs = Set.of();
		List<?> pendingNames;
		long nextId = 200L;
		final CategoryService categories = (CategoryService) Proxy.newProxyInstance(CategoryService.class.getClassLoader(),
				new Class<?>[]{CategoryService.class}, (p, method, args) -> new Category());
		final ProductSpecService specs = (ProductSpecService) Proxy.newProxyInstance(ProductSpecService.class.getClassLoader(),
				new Class<?>[]{ProductSpecService.class}, (p, method, args) -> {
					switch (method.getName()) {
						case "lambdaQuery":
							return new LambdaQueryChainWrapper<ProductSpec>((ProductSpecMapper) null) {
								@Override public List<ProductSpec> list() { return List.copyOf(rows.values()); }
							};
						case "hasDuplicateSpecNames": {
							List<?> names = (List<?>) args[0];
							assertTrue(names.stream().allMatch(name -> name.equals(name.toString().strip())));
							return names.stream().map(name -> name.toString().toLowerCase(Locale.ROOT)).distinct().count() != names.size();
						}
						case "listByIds": {
							Collection<?> ids = (Collection<?>) args[0];
							return ids.stream().map(rows::get).filter(Objects::nonNull).toList();
						}
						case "list": {
							var query = (LambdaQueryWrapper<?>) args[0];
							assertTrue(query.getSqlSegment().contains("product_id"));
							assertTrue(query.getParamNameValuePairs().containsValue(10L));
							return List.copyOf(rows.values());
						}
						case "saveBatch", "updateBatchById": {
							for (Object item : (Collection<?>) args[0]) {
								var spec = (ProductSpec) item;
								if (spec.getId() == null) spec.setId(nextId++);
								assertEquals(10L, spec.getProductId());
								rows.put(spec.getId(), spec);
							}
							break;
						}
						case "removeByIds": ((Collection<?>) args[0]).forEach(rows::remove); break;
						default: throw new AssertionError(method.getName());
					}
					writes++;
					return true;
				});
		final PromotionService promotions = (PromotionService) Proxy.newProxyInstance(PromotionService.class.getClassLoader(),
				new Class<?>[]{PromotionService.class}, (p, method, args) ->
						method.getName().equals("getActivePromotionList") ? List.of() : null);
		final OrderItemMapper orderItems = (OrderItemMapper) Proxy.newProxyInstance(OrderItemMapper.class.getClassLoader(),
				new Class<?>[]{OrderItemMapper.class}, (p, method, args) -> {
					assertEquals("selectPendingStockRestoreItem", method.getName());
					assertEquals(10L, args[0]);
					assertEquals(1, args[1]);
					pendingNames = (List<?>) args[2];
					return pending ? 42L : null;
				});
		final SeckillItemMapper seckillItems = (SeckillItemMapper) Proxy.newProxyInstance(SeckillItemMapper.class.getClassLoader(),
				new Class<?>[]{SeckillItemMapper.class}, (p, method, args) -> {
					assertEquals("selectReservedProductItem", method.getName());
					assertEquals(10L, args[0]);
					Collection<?> specIds = (Collection<?>) args[1];
					boolean reserved = specIds.isEmpty() ? !reservedSpecs.isEmpty() : specIds.stream().anyMatch(reservedSpecs::contains);
					return reserved ? 50L : null;
				});
		final ProductServiceImpl service = new ProductServiceImpl(categories, specs, promotions, null, orderItems, seckillItems) {
			@Override public Product getById(Serializable id) { return product; }
			@Override public LambdaQueryChainWrapper<Product> lambdaQuery() {
				return new LambdaQueryChainWrapper<>(getBaseMapper()) {
					@Override public List<Product> list() { return List.of(product); }
				};
			}
			@Override public LambdaUpdateChainWrapper<Product> lambdaUpdate() {
				return new LambdaUpdateChainWrapper<>(getBaseMapper());
			}
			@Override public ProductMapper getBaseMapper() {
				return (ProductMapper) Proxy.newProxyInstance(ProductMapper.class.getClassLoader(),
						new Class<?>[]{ProductMapper.class}, (p, method, args) -> {
							if ("update".equals(method.getName())) {
								var query = (LambdaUpdateWrapper<?>) args[1];
								String sql = query.getSqlSegment();
								boolean listing = sql.contains("stock >");
								if (listing) {
									assertTrue(sql.contains("stock >"));
									assertTrue(sql.contains("EXISTS (SELECT 1 FROM product_spec"));
									if (product.getStock() == 0 || rows.values().stream().noneMatch(spec -> spec.getStock() > 0)) return 0;
								}
								product.setStatus(listing ? 1 : 0);
								return 1;
							}
							assertEquals("selectOne", method.getName());
							assertTrue(((LambdaQueryWrapper<?>) args[0]).getSqlSegment().contains("FOR UPDATE"));
							return product;
						});
			}
			@Override public boolean save(Product row) { row.setId(10L); return updateById(row); }
			@Override public boolean updateById(Product row) { writes++; product = row; return true; }
			@Override public void clearHomeSectionAllCache() { }
		};

		CartVO cart(Long specId) {
			var entry = new CartItem();
			entry.setId(1L);
			entry.setProductId(10L);
			entry.setQuantity(1);
			entry.setSpecId(specId);
			return new CartItemServiceImpl(service, specs, promotions) {
				@Override public LambdaQueryChainWrapper<CartItem> lambdaQuery() {
					return new LambdaQueryChainWrapper<CartItem>((CartItemMapper) null) {
						@Override public List<CartItem> list() { return List.of(entry); }
					};
				}
			}.listCart(7L).getFirst();
		}

		ProductDTO snapshot(ProductDTO dto) {
			dto.setOriginalStock(product.getStock());
			dto.setOriginalSpecStocks(rows.values().stream()
					.map(row -> new ProductDTO.SpecStockSnapshot(row.getId(), row.getStock())).toList());
			return dto;
		}

		void update(ProductDTO dto) { service.updateProduct(10L, snapshot(dto)); }

		void prepare(int status, Long... ids) {
			product = new Product();
			product.setId(10L);
			product.setHasSpec(1);
			product.setStatus(status);
			product.setStock(0);
			for (Long id : ids) {
				var spec = new ProductSpec();
				spec.setId(id);
				spec.setProductId(10L);
				spec.setSpecName("原规格");
				spec.setStock(0);
				rows.put(id, spec);
			}
		}
	}
}
