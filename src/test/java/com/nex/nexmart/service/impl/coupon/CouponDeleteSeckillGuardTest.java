package com.nex.nexmart.service.impl.coupon;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.nex.nexmart.config.MybatisPlusConfig;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.PointsMallItemMapper;
import com.nex.nexmart.mapper.SeckillItemMapper;
import com.nex.nexmart.mapper.base.CategoryMapper;
import com.nex.nexmart.mapper.base.CouponMapper;
import com.nex.nexmart.mapper.base.ProductMapper;
import org.apache.ibatis.mapping.Environment;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CouponDeleteSeckillGuardTest {
	private JdbcTemplate sql;
	private CouponServiceImpl service;

	@BeforeEach
	void setUp() {
		var source = new JdbcDataSource();
		source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
		sql = new JdbcTemplate(source);
		sql.execute("""
				CREATE TABLE coupon(id BIGINT PRIMARY KEY, name VARCHAR(100), coupon_type INT, status INT, receive_channel INT);
				CREATE TABLE coupon_user(id BIGINT PRIMARY KEY, coupon_id BIGINT);
				CREATE TABLE points_mall_item(id BIGINT PRIMARY KEY, coupon_id BIGINT);
				CREATE TABLE seckill_item(id BIGINT PRIMARY KEY, item_type INT, coupon_id BIGINT);
				""");
		var configuration = new MybatisConfiguration(new Environment("test", new SpringManagedTransactionFactory(), source));
		configuration.setMapUnderscoreToCamelCase(true);
		configuration.addInterceptor(new MybatisPlusConfig().mybatisPlusInterceptor());
		for (Class<?> mapper : List.of(CouponMapper.class, CouponUserMapper.class, PointsMallItemMapper.class,
				SeckillItemMapper.class, CategoryMapper.class, ProductMapper.class)) {
			configuration.addMapper(mapper);
		}
		var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
		service = new CouponServiceImpl(session.getMapper(CouponUserMapper.class), session.getMapper(CategoryMapper.class),
				session.getMapper(ProductMapper.class), null, session.getMapper(PointsMallItemMapper.class),
				session.getMapper(SeckillItemMapper.class));
		ReflectionTestUtils.setField(service, "baseMapper", session.getMapper(CouponMapper.class));
		sql.update("INSERT INTO coupon(id,name,coupon_type,status,receive_channel) VALUES "
				+ "(1,'in-seckill',2,1,3),(2,'free',1,1,NULL),(3,'received',1,1,NULL),(4,'in-mall',1,1,NULL)");
		sql.update("INSERT INTO seckill_item(id,item_type,coupon_id) VALUES (9,2,1)");
		sql.update("INSERT INTO coupon_user(id,coupon_id) VALUES (1,3)");
		sql.update("INSERT INTO points_mall_item(id,coupon_id) VALUES (1,4)");
	}

	@AfterEach
	void close() {
		if (sql != null) sql.execute("SHUTDOWN");
	}

	@Test
	void couponReferencedBySeckillItemCannotBeDeleted() {
		var error = assertThrows(BusinessException.class, () -> service.deleteCoupon(1L));
		assertEquals("该券已被加入秒杀项中，请先在秒杀项管理中删除对应秒杀项", error.getMessage());
		assertEquals(1, count("SELECT COUNT(*) FROM coupon WHERE id=1"));
	}

	@Test
	void couponDeleteStillChecksReceivedAndPointsMallAndSucceedsWhenUnreferenced() {
		assertEquals("已有用户领取，不可删除", assertThrows(BusinessException.class, () -> service.deleteCoupon(3L)).getMessage());
		assertEquals("该券已被用于积分商城中，请先在积分商城管理中删除",
				assertThrows(BusinessException.class, () -> service.deleteCoupon(4L)).getMessage());
		service.deleteCoupon(2L);
		assertEquals(0, count("SELECT COUNT(*) FROM coupon WHERE id=2"));
		sql.update("DELETE FROM seckill_item WHERE coupon_id=1");
		service.deleteCoupon(1L);
		assertEquals(0, count("SELECT COUNT(*) FROM coupon WHERE id=1"));
	}

	private int count(String query) {
		Integer value = sql.queryForObject(query, Integer.class);
		return value == null ? 0 : value;
	}
}
