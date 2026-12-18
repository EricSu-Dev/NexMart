package com.nex.nexmart.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface HomeRecommendationFeedbackMapper {
	@Select("""
			SELECT EXISTS(
			    SELECT 1 FROM home_recommendation_feedback WHERE product_id = #{productId} AND user_id = #{userId}
			)
			""")
	boolean exists(@Param("userId") Long userId, @Param("productId") Long productId);

	@Insert("""
			INSERT INTO home_recommendation_feedback (product_id, user_id, reason)
			VALUES (#{productId}, #{userId}, #{reason})
			ON DUPLICATE KEY UPDATE reason = #{reason}
			""")
	void save(@Param("userId") Long userId, @Param("productId") Long productId, @Param("reason") String reason);

	@Select("""
			SELECT product_id FROM home_recommendation_feedback
			WHERE reason = 'PRICE_TOO_HIGH'
			GROUP BY product_id HAVING COUNT(DISTINCT user_id) >= #{priceThreshold}
			""")
	List<Long> selectPriceExcludedProductIds(@Param("priceThreshold") int priceThreshold);

	@Select("""
			SELECT product_id, reason FROM home_recommendation_feedback WHERE user_id = #{userId}
			""")
	List<Feedback> selectUserFeedback(@Param("userId") Long userId);

	record Feedback(Long productId, String reason) {}
}
