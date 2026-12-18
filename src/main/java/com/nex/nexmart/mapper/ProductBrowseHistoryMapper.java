package com.nex.nexmart.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.nex.nexmart.model.entity.product.ProductBrowseHistory;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nex.nexmart.model.vo.product.BrowseHistoryVO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
* @author Eric
* @description 针对表【product_browse_history(商品浏览记录表)】的数据库操作Mapper
* @createDate 2026-04-04 22:02:54
* @Entity com.nex.nexmart.model.entity.product.ProductBrowseHistory
*/
public interface ProductBrowseHistoryMapper extends BaseMapper<ProductBrowseHistory> {
	@Select("""
			SELECT product_id FROM product_browse_history
			WHERE user_id = #{userId} AND viewed_at >= #{since}
			GROUP BY product_id ORDER BY MAX(viewed_at) DESC, product_id DESC LIMIT 50
			""")
	List<Long> selectRecentViewedProductIds(@Param("userId") Long userId, @Param("since") LocalDateTime since);

	int insertOrUpdate(@Param("userId") Long userId, @Param("productId") Long productId);

	IPage<BrowseHistoryVO> selectHistoryPage(Page<BrowseHistoryVO> page,
	                                         @Param("userId") Long userId,
	                                         @Param("keyword") String keyword,
	                                         @Param("categoryId") Long categoryId,
	                                         @Param("from") LocalDateTime from,
	                                         @Param("before") LocalDateTime before);

	void deleteOldRecords(@Param("userId") Long userId, @Param("max") int max);
}




