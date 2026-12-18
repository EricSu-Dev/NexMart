package com.nex.nexmart.service.intf.product;

import com.nex.nexmart.common.PageResult;
import com.nex.nexmart.model.entity.product.ProductFavorite;
import com.baomidou.mybatisplus.extension.service.IService;
import com.nex.nexmart.model.vo.product.FavoriteProductVO;

import java.time.LocalDateTime;

import java.util.List;

/**
* @author Eric
* @description 针对表【product_favorite(商品收藏表)】的数据库操作Service
* @createDate 2026-04-03 17:42:28
*/
public interface ProductFavoriteService extends IService<ProductFavorite> {
	void addFavorite(Long userId, Long productId);
	void removeFavoriteBatch(Long userId, List<Long> productIds);
	PageResult<FavoriteProductVO> getFavoritePage(Long userId, int page, int size,String keyword,Long categoryId);
	PageResult<FavoriteProductVO> getFavoritePage(Long userId, int page, int size, String keyword, Long categoryId,
	                                     LocalDateTime from, LocalDateTime before);
	boolean isFavorite(Long userId, Long productId);
	Boolean toggle(Long userId, Long productId);
}
