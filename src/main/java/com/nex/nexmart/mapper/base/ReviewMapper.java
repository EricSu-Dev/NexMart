package com.nex.nexmart.mapper.base;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nex.nexmart.model.entity.review.Review;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
* @author Eric
* @description 针对表【review(商品评价)】的数据库操作Mapper
* @createDate 2026-03-29 12:00:48
* @Entity com.nex.nexmart.model.entity.review.Review
*/
public interface ReviewMapper extends BaseMapper<Review> {

	@Select("""
			<script>
			SELECT product_id AS productId, AVG(rating) AS averageRating, COUNT(*) AS reviewCount
			FROM review
			WHERE product_id IN
			<foreach collection="productIds" item="id" open="(" separator="," close=")">#{id}</foreach>
			GROUP BY product_id
			</script>
			""")
	List<RatingSummary> selectRatingSummaries(@Param("productIds") Collection<Long> productIds);

	record RatingSummary(Long productId, Double averageRating, Long reviewCount) {}

}




