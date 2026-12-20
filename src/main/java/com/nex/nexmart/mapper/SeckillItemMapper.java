package com.nex.nexmart.mapper;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.nex.nexmart.model.entity.seckill.SeckillItem;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.nex.nexmart.model.vo.seckill.SeckillCouponItemVO;
import com.nex.nexmart.model.vo.seckill.SeckillProductItemVO;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * @author Eric
 * 针对表【seckill_item(秒杀商品表)】的数据库操作Mapper
 * 2026-04-13 16:10:37
 * com.nex.nexmart.model.entity.seckill.SeckillItem
 */
public interface SeckillItemMapper extends BaseMapper<SeckillItem> {
	@Select("""
			<script>
			SELECT si.id FROM seckill_item si
			LEFT JOIN seckill_activity a ON a.id = si.activity_id
			WHERE si.item_type = 1 AND si.product_id = #{productId} AND si.activity_id IS NOT NULL
			  AND (si.seckill_stock > 0 OR si.stock_settled = FALSE
			       OR (a.status = 1 AND a.end_time >= CURRENT_TIMESTAMP)
			       OR EXISTS (SELECT 1 FROM `order` o WHERE o.seckill_item_id = si.id AND o.status = 1))
			<if test="specIds != null and !specIds.isEmpty()">
			  AND si.product_spec_id IN
			  <foreach collection="specIds" item="id" open="(" separator="," close=")">#{id}</foreach>
			</if>
			LIMIT 1
			</script>
			""")
	Long selectReservedProductItem(@Param("productId") Long productId, @Param("specIds") Collection<Long> specIds);

	@Select("""
			SELECT id FROM seckill_item
			WHERE activity_id = #{activityId}
			LIMIT 1
			""")
	Long selectBoundItem(@Param("activityId") Long activityId);

	@Select("SELECT * FROM seckill_item WHERE id = #{id} FOR UPDATE")
	SeckillItem selectForUpdate(Long id);


	IPage<SeckillProductItemVO> productList(Page<SeckillProductItemVO> pageParam, @Param("onlyUnbound") Boolean onlyUnbound,
			@Param("activityId") Long activityId, @Param("bindingCandidates") boolean bindingCandidates);
	IPage<SeckillCouponItemVO> couponList(Page<SeckillCouponItemVO> pageParam, @Param("onlyUnbound") Boolean onlyUnbound,
			@Param("activityId") Long activityId, @Param("bindingAt") LocalDateTime bindingAt);

	List<SeckillProductItemVO> productListByActivity(Long activityId, Long userId);
	List<SeckillCouponItemVO> couponListByActivity(Long activityId, Long userId);
}




