package com.nex.nexmart.service.impl.order;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.CartItemMapper;
import com.nex.nexmart.model.dto.order.OrderPreviewDTO;
import com.nex.nexmart.model.entity.CartItem;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.service.intf.CartItemService;
import com.nex.nexmart.service.intf.PromotionService;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CheckoutSpecValidationTest {
	@Test
	void onlySelectedItemsAreValidatedForPreviewAndComparison() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "cart-preview"), CartItem.class);
		List<CartItem> rows = List.of(cart(1L, 10L, 101L), cart(2L, 10L, 102L), cart(3L, 10L, 103L),
				cart(4L, 10L, null), cart(5L, 11L, 101L), cart(6L, 11L, null));
		Map<Long, Product> products = Map.of(10L, product(10L, 1), 11L, product(11L, 0));
		Map<Long, ProductSpec> specs = Map.of(101L, spec(101L, 10L), 103L, spec(103L, 99L));
		var lookups = new ArrayList<Collection<?>>();
		CartItemMapper cartMapper = proxy(CartItemMapper.class, (method, args) -> {
			assertEquals("selectList", method);
			var query = (LambdaQueryWrapper<?>) args[0];
			assertTrue(query.getSqlSegment().contains("user_id ="));
			var params = query.getParamNameValuePairs().values();
			assertTrue(params.contains(7L));
			return rows.stream().filter(row -> params.contains(row.getId())).toList();
		});
		var cart = proxy(CartItemService.class, (m, args) -> new LambdaQueryChainWrapper<>(cartMapper));
		var product = proxy(ProductService.class, (m, args) -> ((Collection<?>) args[0]).stream().map(products::get).toList());
		var spec = proxy(ProductSpecService.class, (m, args) -> {
			assertEquals("listByIds", m);
			var ids = (Collection<?>) args[0];
			lookups.add(List.copyOf(ids));
			return ids.stream().filter(specs::containsKey).map(specs::get).toList();
		});
		var promo = proxy(PromotionService.class, (m, args) -> m.equals("getActivePromotionList") ? List.of() : null);
		var pricing = new CheckoutPricingService(cart, product, promo, null, null, spec);

		assertEquals(new BigDecimal("20.00"), pricing.preview(7L, request(1L)).getFinalAmount());
		assertEquals(List.of(List.of(101L)), lookups);
		assertEquals(new BigDecimal("20.00"), pricing.preview(7L, request(6L)).getFinalAmount());
		for (Long id : List.of(2L, 3L, 4L, 5L)) {
			assertTrue(assertThrows(BusinessException.class, () -> pricing.preview(7L, request(id)))
					.getMessage().contains("重新选择"));
		}
		assertThrows(BusinessException.class, () -> pricing.loadForComparison(7L, List.of(1L, 2L)));
	}
	private static OrderPreviewDTO request(Long id) {
		var dto = new OrderPreviewDTO();
		dto.setCartItemIds(List.of(id));
		return dto;
	}
	private static CartItem cart(Long id, Long productId, Long specId) {
		var item = new CartItem();
		item.setId(id);
		item.setProductId(productId);
		item.setSpecId(specId);
		item.setQuantity(1);
		return item;
	}
	private static Product product(Long id, int hasSpec) {
		var product = new Product();
		product.setId(id);
		product.setHasSpec(hasSpec);
		product.setPrice(new BigDecimal("20.00"));
		return product;
	}
	private static ProductSpec spec(Long id, Long productId) {
		var spec = new ProductSpec();
		spec.setId(id);
		spec.setProductId(productId);
		return spec;
	}
	private interface Call { Object call(String method, Object[] args); }
	private static <T> T proxy(Class<T> type, Call call) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
				(p, method, args) -> call.call(method.getName(), args)));
	}
}
