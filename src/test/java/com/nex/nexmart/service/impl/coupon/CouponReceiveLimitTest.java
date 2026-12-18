package com.nex.nexmart.service.impl.coupon;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.exception.GlobalExceptionHandler;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.base.CouponMapper;
import com.nex.nexmart.model.entity.coupon.Coupon;
import com.nex.nexmart.model.entity.coupon.CouponUser;
import com.nex.nexmart.service.intf.coupon.CouponService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CouponReceiveLimitTest {

	@BeforeAll
	static void mapping() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "coupon"), Coupon.class);
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "coupon_user"), CouponUser.class);
	}

	@Test
	void lastAllowedReceiveSucceedsAndNextOneReturnsBusinessLimitMessage() {
		var last = new Fixture(2);
		last.service.receiveCoupon(28L, 2L);
		assertEquals(1, last.inserted.size());
		assertEquals(2L, last.inserted.getFirst().getUserId());
		assertEquals(28L, last.inserted.getFirst().getCouponId());
		assertEquals(2, last.updateCalls, "校验通过后才扣减券库存");
		assertEquals(3, last.coupon.getPerLimit(), "不应改变每人限领数");

		var exceeded = new Fixture(3);
		var error = assertThrows(BusinessException.class, () -> exceeded.service.receiveCoupon(28L, 2L));
		assertEquals("已达领取上限", error.getMessage());
		assertEquals(0, exceeded.inserted.size(), "超限时不得写入领取记录");
		assertEquals(1, exceeded.updateCalls, "超限时只做加锁更新，不扣减券库存");
		assertEquals(3, exceeded.coupon.getPerLimit());

		var result = new GlobalExceptionHandler().handleBusinessException(error);
		assertEquals(400, result.getCode());
		assertEquals("已达领取上限", result.getMsg());
	}

	private static final class Fixture {
		final Coupon coupon = new Coupon();
		final List<CouponUser> inserted = new ArrayList<>();
		final long existingCount;
		int updateCalls;

		Fixture(long existingCount) {
			this.existingCount = existingCount;
			coupon.setId(28L);
			coupon.setName("零食补贴");
			coupon.setCouponType(1);
			coupon.setTotal(100);
			coupon.setRemained(50);
			coupon.setPerLimit(3);
			coupon.setValidDays(7);
			coupon.setStatus(1);
			coupon.setReceiveStart(LocalDateTime.now().minusDays(1));
			coupon.setReceiveEnd(LocalDateTime.now().plusDays(1));
		}

		final CouponService couponService = (CouponService) Proxy.newProxyInstance(CouponService.class.getClassLoader(),
				new Class<?>[]{CouponService.class}, (proxy, method, args) -> switch (method.getName()) {
					case "getById" -> coupon;
					case "lambdaUpdate" -> new LambdaUpdateChainWrapper<Coupon>((CouponMapper) null) {
						@Override
						public boolean update() {
							updateCalls++;
							return true;
						}
					};
					default -> throw new AssertionError(method.getName());
				});

		final CouponUserMapper couponUserMapper = (CouponUserMapper) Proxy.newProxyInstance(CouponUserMapper.class.getClassLoader(),
				new Class<?>[]{CouponUserMapper.class}, (proxy, method, args) -> {
					assertEquals("insert", method.getName());
					inserted.add((CouponUser) args[0]);
					return 1;
				});

		final CouponUserServiceImpl service = new CouponUserServiceImpl(couponUserMapper, couponService, null, null, null) {
			@Override
			public LambdaQueryChainWrapper<CouponUser> lambdaQuery() {
				return new LambdaQueryChainWrapper<>((CouponUserMapper) null) {
					@Override
					public Long count() {
						return existingCount;
					}
				};
			}
		};
	}
}
