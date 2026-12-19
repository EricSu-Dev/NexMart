package com.nex.nexmart.service.impl.checkinPoint;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.conditions.update.LambdaUpdateChainWrapper;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.CouponUserMapper;
import com.nex.nexmart.mapper.PointsMallItemMapper;
import com.nex.nexmart.mapper.UserPointsMapper;
import com.nex.nexmart.mapper.base.CouponMapper;
import com.nex.nexmart.service.intf.checkinPoint.UserPointsService;
import com.nex.nexmart.service.intf.coupon.CouponService;
import org.apache.ibatis.mapping.Environment;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Proxy;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PointsMallExchangeTest {
	private JdbcTemplate sql;
	private TransactionTemplate transaction;
	private PointsMallItemServiceImpl mall;

	@BeforeEach
	void setUp() {
		var source = new JdbcDataSource();
		source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
		sql = new JdbcTemplate(source);
		transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
		sql.execute("""
				CREATE TABLE coupon(id BIGINT PRIMARY KEY, name VARCHAR(100), coupon_type INTEGER, discount_type INTEGER,
				min_amount DECIMAL, discount_amount DECIMAL, discount_rate DECIMAL, scope INTEGER, scope_id BIGINT,
				total INTEGER, remained INTEGER, per_limit INTEGER, receive_start TIMESTAMP, receive_end TIMESTAMP,
				receive_channel INTEGER, valid_days INTEGER, status INTEGER, created_at TIMESTAMP, updated_at TIMESTAMP)
				""");
		sql.execute("""
				CREATE TABLE coupon_user(id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id BIGINT, coupon_id BIGINT,
				coupon_type INTEGER, status INTEGER, received_at TIMESTAMP, expire_at TIMESTAMP, created_at TIMESTAMP,
				updated_at TIMESTAMP, CONSTRAINT reject_test_user CHECK (user_id <> 9))
				""");
		sql.execute("""
				CREATE TABLE points_mall_item(id BIGINT PRIMARY KEY, coupon_id BIGINT, points_cost INTEGER,
				status INTEGER, created_at TIMESTAMP, updated_at TIMESTAMP)
				""");
		sql.execute("""
				CREATE TABLE user_points(id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id BIGINT, total_points INTEGER,
				created_at TIMESTAMP, updated_at TIMESTAMP)
				""");
		sql.update("INSERT INTO coupon (id, name, total, remained, per_limit, valid_days, status) VALUES "
				+ "(18,'十积分券',20,19,1,7,1),(19,'不限量券',-1,0,1,7,1)");
		sql.update("INSERT INTO points_mall_item (id, coupon_id, points_cost, status) VALUES (1,18,10,1),(2,19,10,1)");
		sql.update("INSERT INTO user_points (user_id, total_points) VALUES (7,110),(8,110),(9,110),(10,10)");
		sql.update("INSERT INTO coupon_user (user_id, coupon_id, status) VALUES (7,18,1)");

		var configuration = new MybatisConfiguration(new Environment("test", new SpringManagedTransactionFactory(), source));
		configuration.setMapUnderscoreToCamelCase(true);
		configuration.addMapper(CouponMapper.class);
		configuration.addMapper(CouponUserMapper.class);
		configuration.addMapper(PointsMallItemMapper.class);
		configuration.addMapper(UserPointsMapper.class);
		var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
		var couponMapper = session.getMapper(CouponMapper.class);
		var coupons = (CouponService) Proxy.newProxyInstance(CouponService.class.getClassLoader(),
				new Class<?>[]{CouponService.class}, (proxy, method, args) -> switch (method.getName()) {
					case "lambdaQuery" -> new LambdaQueryChainWrapper<>(couponMapper);
					case "lambdaUpdate" -> new LambdaUpdateChainWrapper<>(couponMapper);
					default -> throw new AssertionError(method);
				});
		var userPointsMapper = session.getMapper(UserPointsMapper.class);
		var points = (UserPointsService) Proxy.newProxyInstance(UserPointsService.class.getClassLoader(),
				new Class<?>[]{UserPointsService.class}, (proxy, method, args) -> switch (method.getName()) {
					case "lambdaQuery" -> new LambdaQueryChainWrapper<>(userPointsMapper);
					case "writeLog" -> null;
					default -> throw new AssertionError(method);
				});
		mall = new PointsMallItemServiceImpl(coupons, session.getMapper(CouponUserMapper.class), points, userPointsMapper);
		ReflectionTestUtils.setField(mall, "baseMapper", session.getMapper(PointsMallItemMapper.class));
	}

	@AfterEach
	void closeDatabase() {
		sql.execute("SHUTDOWN");
	}

	@Test
	void onlyUnclaimedAccountCanExchangeAndRetryKeepsBalanceAndStock() {
		assertEquals("已达领取上限", assertThrows(BusinessException.class,
				() -> transaction.execute(status -> mall.exchange(7L, 1L))).getMessage());
		assertEquals(110, balance(7));
		assertEquals(19, stock(18));

		var exchanged = transaction.execute(status -> mall.exchange(8L, 1L));
		assertEquals(100, exchanged.getRemainPoints());
		assertEquals(18, stock(18));
		assertEquals("已达领取上限", assertThrows(BusinessException.class,
				() -> transaction.execute(status -> mall.exchange(8L, 1L))).getMessage());
		assertEquals(100, balance(8));
		assertEquals(18, stock(18));
	}

	@Test
	void unlimitedStockAndExactPointsRemainExchangeable() {
		var exchanged = transaction.execute(status -> mall.exchange(10L, 2L));
		assertEquals(0, exchanged.getRemainPoints());
		assertEquals(0, stock(19));
		assertEquals(1, sql.queryForObject("SELECT COUNT(*) FROM coupon_user WHERE user_id = 10 AND coupon_id = 19",
				Integer.class));
	}

	@Test
	void failedIssuanceRollsBackPointsAndStock() {
		assertThrows(DataIntegrityViolationException.class, () -> transaction.execute(status -> mall.exchange(9L, 1L)));
		assertEquals(110, balance(9));
		assertEquals(19, stock(18));
	}

	private int balance(long userId) {
		return sql.queryForObject("SELECT total_points FROM user_points WHERE user_id = ?", Integer.class, userId);
	}

	private int stock(long couponId) {
		return sql.queryForObject("SELECT remained FROM coupon WHERE id = ?", Integer.class, couponId);
	}
}
