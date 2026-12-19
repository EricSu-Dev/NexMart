package com.nex.nexmart.service.impl.review;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.nex.nexmart.controller.user.product.ReviewController;
import com.nex.nexmart.exception.BusinessException;
import com.nex.nexmart.mapper.base.ReviewCommentMapper;
import com.nex.nexmart.mapper.base.UserMapper;
import com.nex.nexmart.model.entity.User;
import com.nex.nexmart.model.entity.review.ReviewComment;
import com.nex.nexmart.model.vo.review.ReviewCommentVO;
import com.nex.nexmart.security.SecurityUserDetails;
import com.nex.nexmart.service.intf.UserService;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReviewCommentDeletionTest {
	private SqlSession session;
	private ReviewController controller;

	@BeforeEach
	void setUp() throws Exception {
		var source = new UnpooledDataSource("org.h2.Driver",
				"jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
		var configuration = new MybatisConfiguration(new Environment("test", new JdbcTransactionFactory(), source));
		configuration.setMapUnderscoreToCamelCase(true);
		configuration.addMapper(ReviewCommentMapper.class);
		session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession();
		try (var sql = session.getConnection().createStatement()) {
			sql.execute("""
					CREATE TABLE review_comment(id BIGINT PRIMARY KEY, review_id BIGINT, user_id BIGINT,
					parent_id BIGINT, content VARCHAR(100), created_at TIMESTAMP)
					""");
			sql.execute("""
					INSERT INTO review_comment (id, review_id, user_id, parent_id) VALUES
					(1, 10, 7, NULL), (2, 10, 7, 1), (3, 10, 8, 1),
					(4, 10, 7, NULL), (5, 10, 8, 3), (6, 20, 8, 1)
					""");
		}
		var comments = new ReviewCommentServiceImpl();
		ReflectionTestUtils.setField(comments, "baseMapper", session.getMapper(ReviewCommentMapper.class));
		var users = (UserService) Proxy.newProxyInstance(UserService.class.getClassLoader(),
				new Class<?>[]{UserService.class}, (proxy, method, args) -> {
					assertEquals("lambdaQuery", method.getName());
					return new LambdaQueryChainWrapper<User>((UserMapper) null) {
						@Override
						public List<User> list() {
							return List.of();
						}
					};
				});
		controller = new ReviewController(new ReviewServiceImpl(null, comments, null, null, users, null));
	}

	@AfterEach
	void closeSession() {
		session.close();
	}

	@Test
	void deletingOwnLeafSucceedsAndRefreshRemovesOnlyThatReply() {
		assertEquals(List.of(2L, 3L), replies());
		assertEquals(200, controller.deleteComment(10L, 2L, user(7L)).getCode());
		assertEquals(List.of(3L), replies());
		assertThrows(BusinessException.class, () -> controller.deleteComment(10L, 2L, user(7L)));
	}

	@Test
	void deletesRootWithoutReplies() {
		controller.deleteComment(10L, 4L, user(7L));
		assertEquals(List.of(1L), roots());
	}

	@Test
	void deletesParentAndItsRepliesWithoutTouchingOtherReviews() {
		controller.deleteComment(10L, 1L, user(7L));
		assertEquals(List.of(4L, 6L), session.getMapper(ReviewCommentMapper.class).selectList(null)
				.stream().map(ReviewComment::getId).sorted().toList());
		assertEquals(List.of(4L), roots());
	}

	@Test
	void rejectsOtherAuthorsAndWrongReviewIds() {
		assertThrows(BusinessException.class, () -> controller.deleteComment(10L, 3L, user(7L)));
		assertThrows(BusinessException.class, () -> controller.deleteComment(20L, 2L, user(7L)));
		assertEquals(List.of(2L, 3L), replies());
	}

	private List<Long> roots() {
		return controller.comments(10L).getData().stream().map(ReviewCommentVO::getId).sorted().toList();
	}

	private List<Long> replies() {
		return controller.comments(10L).getData().stream().filter(comment -> comment.getId() == 1L)
				.flatMap(comment -> comment.getReplies().stream()).map(ReviewCommentVO::getId).sorted().toList();
	}

	private static SecurityUserDetails user(long id) {
		User user = new User();
		user.setId(id);
		return new SecurityUserDetails(user);
	}
}
