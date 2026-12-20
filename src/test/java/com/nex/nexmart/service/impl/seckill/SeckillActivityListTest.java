package com.nex.nexmart.service.impl.seckill;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.nex.nexmart.config.MybatisPlusConfig;
import com.nex.nexmart.mapper.base.SeckillActivityMapper;
import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SeckillActivityListTest {

	@BeforeAll
	static void mapping() {
		TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), "seckill_activity"), SeckillActivity.class);
	}

	@Test
	void activityTypeFilterIsNotBypassedByTimeBranches() throws Exception {
		try (var fixture = new Fixture()) {
			LocalDateTime now = LocalDateTime.now();
			// type=2 进行中
			fixture.activity(1, 2, 1, now.minusHours(1), now.plusHours(1));
			// type=1 未开始（7 天内），不应出现在订单券类型
			fixture.activity(2, 1, 1, now.plusHours(1), now.plusHours(2));
			// type=1 近 7 天已结束，不应出现在订单券类型
			fixture.activity(3, 1, 1, now.minusDays(2), now.minusHours(1));
			// type=2 已禁用，不应出现
			fixture.activity(4, 2, 0, now.minusHours(1), now.plusHours(1));
			// type=2 未开始（7 天内）
			fixture.activity(5, 2, 1, now.plusDays(2), now.plusDays(3));
			// type=2 结束超过 7 天，不应出现
			fixture.activity(6, 2, 1, now.minusDays(10), now.minusDays(8));
			// type=1 进行中
			fixture.activity(7, 1, 1, now.minusHours(2), now.plusMinutes(90));

			assertEquals(List.of(1L, 5L), fixture.service.listActivity(2).stream().map(vo -> vo.getId()).toList());
			assertEquals(List.of(3L, 7L, 2L), fixture.service.listActivity(1).stream().map(vo -> vo.getId()).toList());
		}
	}

	private static final class Fixture implements AutoCloseable {
		final SqlSession session;
		final SeckillActivityServiceImpl service;

		Fixture() throws Exception {
			var source = new UnpooledDataSource("org.h2.Driver",
					"jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
			var configuration = new MybatisConfiguration(new Environment("test", new JdbcTransactionFactory(), source));
			configuration.setMapUnderscoreToCamelCase(true);
			MybatisPlusInterceptor interceptor = new MybatisPlusConfig().mybatisPlusInterceptor();
			configuration.addInterceptor(interceptor);
			configuration.addMapper(SeckillActivityMapper.class);
			session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession();
			execute("""
					CREATE TABLE seckill_activity(id BIGINT PRIMARY KEY, name VARCHAR(100), activity_type INTEGER,
					description VARCHAR(500), start_time TIMESTAMP, end_time TIMESTAMP, status INTEGER,
					created_at TIMESTAMP, updated_at TIMESTAMP)
					""");
			service = new SeckillActivityServiceImpl(null, new StubRedis(), null, null);
			var baseMapper = ServiceImpl.class.getDeclaredField("baseMapper");
			baseMapper.setAccessible(true);
			baseMapper.set(service, session.getMapper(SeckillActivityMapper.class));
		}

		void activity(long id, int type, int status, LocalDateTime start, LocalDateTime end) throws SQLException {
			execute("INSERT INTO seckill_activity VALUES (?,?,?,?,?,?,?,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)",
					id, "活动" + id, type, "描述", start, end, status);
		}

		void execute(String sql, Object... arguments) throws SQLException {
			try (var statement = session.getConnection().prepareStatement(sql)) {
				for (int i = 0; i < arguments.length; i++) statement.setObject(i + 1, arguments[i]);
				statement.executeUpdate();
			}
			session.clearCache();
		}

		@Override
		public void close() {
			session.close();
		}
	}

	private static final class StubRedis extends RedisTemplate<String, String> {
		@Override
		@SuppressWarnings("unchecked")
		public ValueOperations<String, String> opsForValue() {
			return (ValueOperations<String, String>) Proxy.newProxyInstance(ValueOperations.class.getClassLoader(),
					new Class<?>[]{ValueOperations.class}, (proxy, method, args) -> switch (method.getName()) {
						case "get" -> null;
						case "setIfAbsent" -> true;
						case "set" -> null;
						default -> throw new AssertionError(method.getName());
					});
		}

		@Override
		public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
			return null;
		}
	}
}
