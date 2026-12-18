package com.nex.nexmart.service.impl.seckill;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import com.nex.nexmart.mapper.base.ProductSpecMapper;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.dto.seckill.BindSeckillItemDTO;
import com.nex.nexmart.model.entity.product.Product;
import com.nex.nexmart.model.entity.product.ProductSpec;
import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import com.nex.nexmart.model.entity.seckill.SeckillItem;
import com.nex.nexmart.service.intf.product.ProductService;
import com.nex.nexmart.service.intf.product.ProductSpecService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SeckillUnbindStockTest {
	@BeforeAll
	static void mapping() {
		for (var type : List.of(Product.class, ProductSpec.class, SeckillItem.class, SeckillActivity.class)) {
			TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), type.getName()), type);
		}
	}

	@Test
	void boundItemRestoresOnlyItsOwnSpecAndProductBeforeUnbinding() {
		var f = new Fixture();
		f.service.deleteBind(f.request());
		assertEquals(List.of("spec", "product", "status", "detach"), f.writes);
		assertNull(f.item.getActivityId());
	}

	@Test
	void missingSpecLeavesProductUntouchedAndKeepsBinding() {
		var f = new Fixture();
		f.specMatches = false;
		assertTrue(assertThrows(BusinessException.class, () -> f.service.deleteBind(f.request())).getMessage().contains("规格库存归还失败"));
		assertEquals(List.of("spec"), f.writes);
		assertEquals(30L, f.item.getActivityId());
	}

	@Test
	void expiredTaskRecordsSettlementAndLaterUnbindDoesNotReturnAgain() {
		var f = new Fixture();
		f.activity.setEndTime(LocalDateTime.now().minusHours(1));
		f.service.returnExpiredActivityStock();
		assertEquals(List.of("spec", "product", "status", "zero", "disable"), f.writes);
		assertEquals(0, f.item.getSeckillStock());
		f.writes.clear();
		f.service.deleteBind(f.request());
		assertEquals(List.of("detach"), f.writes);
	}

	@Test
	void reservedItemQueryDistinguishesPositiveStockAndActiveBinding() {
		var cfg = new MybatisConfiguration();
		cfg.addMapper(SeckillItemMapper.class);
		var statement = cfg.getMappedStatement(SeckillItemMapper.class.getName() + ".selectReservedProductItem");
		var sql = statement.getBoundSql(Map.of("productId", 10L, "specIds", List.of(101L)));
		assertTrue(sql.getSql().contains("si.seckill_stock > 0 OR (a.status = 1 AND a.end_time >= CURRENT_TIMESTAMP)"));
		assertTrue(sql.getSql().contains("si.product_spec_id IN"));
		assertEquals(2, sql.getParameterMappings().size());
	}

	private static class Fixture {
		final List<String> writes = new ArrayList<>();
		final SeckillActivity activity = new SeckillActivity();
		final SeckillItem item = new SeckillItem();
		boolean specMatches = true;

		Fixture() {
			activity.setId(30L);
			activity.setStatus(1);
			activity.setActivityType(1);
			activity.setEndTime(LocalDateTime.now().plusHours(1));
			item.setId(7L);
			item.setActivityId(30L);
			item.setProductId(10L);
			item.setProductSpecId(101L);
			item.setSeckillStock(4);
		}

		final SeckillActivityMapper activities = proxy(SeckillActivityMapper.class, (method, args) -> {
			if ("selectById".equals(method)) return activity;
			if ("selectList".equals(method)) return List.of(activity);
			writes.add("disable");
			activity.setStatus(2);
			return 1;
		});
		final SeckillItemMapper items = proxy(SeckillItemMapper.class, (method, args) -> {
			if ("selectList".equals(method)) {
				var query = (LambdaQueryWrapper<?>) args[0];
				assertTrue(query.getSqlSegment().contains("activity_id ="));
				assertTrue(query.getParamNameValuePairs().containsValue(30L));
				return List.of(item);
			}
			var update = (LambdaUpdateWrapper<?>) args[1];
			String where = update.getSqlSegment();
			assertTrue(where.contains("seckill_stock ="));
			assertTrue(update.getParamNameValuePairs().containsValue(item.getSeckillStock()));
			if (update.getSqlSet().contains("activity_id=")) {
				writes.add("detach");
				item.setActivityId(null);
			} else {
				writes.add("zero");
				item.setSeckillStock(0);
			}
			return 1;
		});
		final ProductSpecMapper variants = proxy(ProductSpecMapper.class, (method, args) -> {
			var update = (LambdaUpdateWrapper<?>) args[1];
			assertTrue(update.getSqlSegment().contains("product_id ="));
			assertTrue(update.getParamNameValuePairs().values().containsAll(List.of(101L, 10L)));
			assertEquals("stock = stock + 4", update.getSqlSet());
			writes.add("spec");
			return specMatches ? 1 : 0;
		});
		final ProductMapper products = proxy(ProductMapper.class, (method, args) -> {
			var update = (LambdaUpdateWrapper<?>) args[1];
			if (update.getSqlSet().contains("stock = stock + 4")) {
				assertTrue(update.getSqlSegment().contains("has_spec ="));
				writes.add("product");
			} else {
				assertTrue(update.getSqlSegment().contains("status ="));
				writes.add("status");
			}
			return 1;
		});
		final ProductService product = proxy(ProductService.class, (m, args) -> new LambdaUpdateChainWrapper<>(products));
		final ProductSpecService variant = proxy(ProductSpecService.class, (m, args) -> new LambdaUpdateChainWrapper<>(variants));
		final RedisTemplate<String, String> redis = new RedisTemplate<>() {
			@Override public Boolean delete(String key) { return true; }
			@Override public Long delete(Collection<String> keys) { return (long) keys.size(); }
		};
		final SeckillItemServiceImpl service = new SeckillItemServiceImpl(null, product, activities, null, null,
				variant, activities, redis) {
			@Override public LambdaQueryChainWrapper<SeckillItem> lambdaQuery() {
				return new LambdaQueryChainWrapper<>(items);
			}
			@Override public LambdaUpdateChainWrapper<SeckillItem> lambdaUpdate() {
				return new LambdaUpdateChainWrapper<>(items);
			}
		};

		BindSeckillItemDTO request() {
			var dto = new BindSeckillItemDTO();
			dto.setActivityId(activity.getId());
			dto.setItemIds(List.of(item.getId()));
			return dto;
		}
	}
	private interface Call { Object call(String method, Object[] args); }
	private static <T> T proxy(Class<T> type, Call call) {
		return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
				(p, method, args) -> call.call(method.getName(), args)));
	}
}
