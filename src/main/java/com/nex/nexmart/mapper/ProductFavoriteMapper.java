package com.nex.nexmart.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.nex.nexmart.model.entity.product.ProductFavorite;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nex.nexmart.model.vo.product.FavoriteProductVO;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
* @author Eric
* @description 针对表【product_favorite(商品收藏表)】的数据库操作Mapper
* @createDate 2026-04-03 17:42:28
* @Entity com.nex.nexmart.model.entity.product.ProductFavorite
*/
public interface ProductFavoriteMapper extends BaseMapper<ProductFavorite> {
	@Select("""
			SELECT product_id FROM product_favorite
			WHERE user_id = #{userId}
			ORDER BY created_at DESC, id DESC LIMIT 50
			""")
	List<Long> selectRecentFavoriteProductIds(@Param("userId") Long userId);

	IPage<FavoriteProductVO> selectFavoritePage(Page<FavoriteProductVO> page,
	                                            @Param("userId") Long userId,
	                                            @Param("keyword") String keyword,
	                                            @Param("categoryId") Long categoryId,
	                                            @Param("from") LocalDateTime from,
	                                            @Param("before") LocalDateTime before);
}




