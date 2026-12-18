package com.nex.nexmart.service.impl.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.nex.nexmart.model.entity.order.OrderItem;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.ProductSpecMapper;
import com.nex.nexmart.model.entity.CartItem;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StockDeductionTest {
	@BeforeAll
	static void mappings() {
		for (Class<?> entity : List.of(Product.class, ProductSpec.class))
			TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), entity.getName()), entity);
	}

	@Test
	void twoSpecsUseActualDatabaseStockForSoldOutAndRejectFurtherOrders() throws Exception {
		var stock = new FakeStock();
		var products = proxy(ProductService.class, (method, args) -> {
			assertEquals("lambdaUpdate", method);
			return new LambdaUpdateChainWrapper<>(stock.productMapper());
		});
		var specs = proxy(ProductSpecService.class, (method, args) -> {
			assertEquals("lambdaUpdate", method);
			return new LambdaUpdateChainWrapper<>(stock.specMapper());
		});
		var redis = new RedisTemplate<String, String>() {
			@Override public Long delete(Collection<String> keys) { return 0L; }
		};
		var service = new OrderServiceImpl(null, null, products, null, specs, null, null, null, null,
				null, null, null, null, null, null, redis);
		var method = OrderServiceImpl.class.getDeclaredMethod("deductStock", CartItem.class, Product.class, Map.class);
		method.setAccessible(true);
		var product = new Product(); product.setId(10L); product.setHasSpec(1); product.setStock(5); product.setStatus(1);
		var black = spec(1L); var white = spec(2L);
		var specMap = Map.of(1L, black, 2L, white);
		var noSpec = new CartItem(); noSpec.setQuantity(1);
		for (CartItem stale : List.of(noSpec, cart(99L, 1))) {
			var error = assertThrows(InvocationTargetException.class, () -> method.invoke(service, stale, product, specMap));
			assertTrue(error.getCause().getMessage().contains("重新选择"));
			assertEquals(5, stock.productStock);
		}
		method.invoke(service, cart(1L, 2), product, specMap);
		assertEquals(3, stock.productStock);
		assertEquals(1, stock.productStatus);
		method.invoke(service, cart(2L, 3), product, specMap);
		assertEquals(0, stock.productStock);
		assertEquals(2, stock.productStatus);
		assertThrows(InvocationTargetException.class, () -> method.invoke(service, cart(2L, 1), product, specMap));
		assertEquals(0, stock.productStock);
	}

	@Test
	void renamedSpecCannotUseStaleSnapshotInConditionalDeduction() throws Exception {
		var stock = new FakeStock();
		stock.currentName = "已改名";
		var products = proxy(ProductService.class, (method, args) -> new LambdaUpdateChainWrapper<>(stock.productMapper()));
		var specs = proxy(ProductSpecService.class, (method, args) -> new LambdaUpdateChainWrapper<>(stock.specMapper()));
		var service = new OrderServiceImpl(null, null, products, null, specs, null, null, null, null,
				null, null, null, null, null, null, null);
		var method = OrderServiceImpl.class.getDeclaredMethod("deductStock", CartItem.class, Product.class, Map.class);
		method.setAccessible(true);
		var product = new Product(); product.setId(10L); product.setHasSpec(1);
		var error = assertThrows(InvocationTargetException.class,
				() -> method.invoke(service, cart(1L, 1), product, Map.of(1L, spec(1L))));
		assertTrue(error.getCause().getMessage().contains("请刷新后重新结算"));
		assertEquals(2, stock.specs.get(1L));
		// The production createOrder entry uses Spring's transaction for the earlier product update.
		assertNotNull(OrderServiceImpl.class.getMethod("createOrder",
				com.nex.nexmart.model.dto.order.OrderCreateDTO.class, Long.class)
				.getAnnotation(org.springframework.transaction.annotation.Transactional.class));
	}

	@Test
	void cancellationRefusesDuplicateOrMissingSpecBeforeRestoringStock() throws Exception {
		var writes = new ArrayList<String>();
		var matches = new ArrayList<ProductSpec>();
		var product = new Product(); product.setId(10L); product.setHasSpec(1);
		var productMapper = proxy(ProductMapper.class, (method, args) -> {
			if ("selectOne".equals(method)) {
				assertTrue(((LambdaQueryWrapper<?>) args[0]).getSqlSegment().contains("FOR UPDATE"));
				return product;
			}
			writes.add("product");
			return 1;
		});
		var specMapper = proxy(ProductSpecMapper.class, (method, args) -> {
			if ("selectList".equals(method)) {
				var query = (LambdaQueryWrapper<?>) args[0];
				assertTrue(query.getSqlSegment().contains("LIMIT 2 FOR UPDATE"));
				assertTrue(query.getParamNameValuePairs().containsValue("原规格"));
				return List.copyOf(matches);
			}
			var update = (LambdaUpdateWrapper<?>) args[1];
			assertTrue(update.getSqlSegment().contains("id ="));
			assertTrue(update.getParamNameValuePairs().containsValue(1L));
			writes.add("spec");
			return 1;
		});
		var products = proxy(ProductService.class, (method, args) -> "lambdaQuery".equals(method)
				? new LambdaQueryChainWrapper<>(productMapper) : new LambdaUpdateChainWrapper<>(productMapper));
		var specs = proxy(ProductSpecService.class, (method, args) -> "lambdaQuery".equals(method)
				? new LambdaQueryChainWrapper<>(specMapper) : new LambdaUpdateChainWrapper<>(specMapper));
		var service = new OrderServiceImpl(null, null, products, null, specs, null, null, null, null,
				null, null, null, null, null, null, null);
		var method = OrderServiceImpl.class.getDeclaredMethod("restoreOrdinaryStock", OrderItem.class);
		method.setAccessible(true);
		var item = new OrderItem(); item.setProductId(10L); item.setSpecName("原规格"); item.setQuantity(2);
		assertThrows(InvocationTargetException.class, () -> method.invoke(service, item));
		matches.addAll(List.of(spec(1L), spec(2L)));
		assertThrows(InvocationTargetException.class, () -> method.invoke(service, item));
		assertTrue(writes.isEmpty());
		matches.removeLast();
		method.invoke(service, item);
		assertEquals(List.of("product", "spec", "product"), writes);
	}

	private static CartItem cart(long spec, int quantity) {
		var item = new CartItem(); item.setSpecId(spec); item.setQuantity(quantity); return item;
	}
	private static ProductSpec spec(long id) {
		var spec = new ProductSpec(); spec.setId(id); spec.setProductId(10L); spec.setSpecName("原规格"); return spec;
	}
	private interface Call { Object call(String name, Object[] args); }
	private static <T> T proxy(Class<T> type, Call call) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
				(proxy, method, args) -> call.call(method.getName(), args)));
	}
	private static class FakeStock {
		int productStock = 5;
		int productStatus = 1;
		Map<Long, Integer> specs = new HashMap<>(Map.of(1L, 2, 2L, 3));
		String currentName = "原规格";

		ProductMapper productMapper() {
			return proxy(ProductMapper.class, (name, args) -> {
				assertEquals("update", name);
				var wrapper = (LambdaUpdateWrapper<?>) args[1];
				String where = wrapper.getSqlSegment();
				assertTrue(where.contains("status =") && where.contains("stock"));
				if (wrapper.getSqlSet().contains("stock = stock -")) {
					int quantity = Integer.parseInt(wrapper.getSqlSet().replaceAll(".*stock = stock - (\\d+).*", "$1"));
					if (productStatus != 1 || productStock < quantity) return 0;
					productStock -= quantity;
					return 1;
				}
				if (productStatus == 1 && productStock == 0) { productStatus = 2; return 1; }
				return 0;
			});
		}
		ProductSpecMapper specMapper() {
			return proxy(ProductSpecMapper.class, (name, args) -> {
				assertEquals("update", name);
				var wrapper = (LambdaUpdateWrapper<?>) args[1];
				String where = wrapper.getSqlSegment();
				assertTrue(where.contains("product_id =") && where.contains("stock >="));
				assertTrue(where.contains("CAST(spec_name AS BINARY)"));
				var values = wrapper.getParamNameValuePairs().values();
				if (!values.contains(currentName)) return 0;
				long id = values.stream().filter(v -> v instanceof Long && !v.equals(10L)).map(v -> (Long) v).findFirst().orElseThrow();
				int quantity = Integer.parseInt(wrapper.getSqlSet().replaceAll(".*stock = stock - (\\d+).*", "$1"));
				if (specs.get(id) < quantity) return 0;
				specs.put(id, specs.get(id) - quantity);
				return 1;
			});
		}
	}
}
