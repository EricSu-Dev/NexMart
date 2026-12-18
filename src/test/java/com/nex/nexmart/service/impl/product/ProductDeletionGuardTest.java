package com.nex.nexmart.service.impl.product;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.OrderItemMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ProductDeletionGuardTest {
	@BeforeAll
	static void mapping() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "products"), Product.class);
	}

	@Test
	void unfinishedOrdersPreventDeletionBeforeSpecsOrProductAreRemoved() throws Exception {
		for (int state : List.of(1, 2, 3)) {
			var calls = new ArrayList<String>();
			Product product = new Product(); product.setId(10L);
			ProductMapper products = proxy(ProductMapper.class, (method, args) -> {
				calls.add(method);
				if (method.equals("selectOne")) return product;
				throw new AssertionError("unexpected product operation " + method);
			});
			OrderItemMapper items = proxy(OrderItemMapper.class, (method, args) -> {
				assertEquals("selectUnfinishedOrderItemForUpdate", method);
				assertEquals(List.of(10L, 1, 2, 3), List.of(args));
				return state > 0 ? 42L : null;
			});
			ProductSpecService specs = proxy(ProductSpecService.class, (method, args) -> {
				throw new AssertionError("specs must not be deleted");
			});
			var service = new ProductServiceImpl(null, specs, null, null, items, null);
			injectBaseMapper(service, products);
			assertTrue(assertThrows(BusinessException.class, () -> service.deleteProduct(10L))
					.getMessage().contains("存在未完成订单"));
			assertEquals(List.of("selectOne"), calls);
		}
	}

	private interface Call { Object invoke(String method, Object[] args); }
	private static <T> T proxy(Class<T> type, Call call) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
				(proxy, method, args) -> call.invoke(method.getName(), args)));
	}
	private static void injectBaseMapper(Object target, ProductMapper mapper) throws Exception {
		Class<?> type = target.getClass();
		while (type != null) {
			try {
				Field field = type.getDeclaredField("baseMapper");
				field.setAccessible(true); field.set(target, mapper); return;
			} catch (NoSuchFieldException ignored) { type = type.getSuperclass(); }
		}
		throw new NoSuchFieldException("baseMapper");
	}
}
