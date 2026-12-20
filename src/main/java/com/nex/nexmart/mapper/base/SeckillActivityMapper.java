package com.nex.nexmart.mapper.base;

import com.nex.nexmart.model.entity.seckill.SeckillActivity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
* @author Eric
* @description 针对表【seckill_activity(秒杀活动表)】的数据库操作Mapper
* @createDate 2026-04-13 16:10:34
* @Entity com.nex.nexmart.model.entity.seckill.SeckillActivity
*/
public interface SeckillActivityMapper extends BaseMapper<SeckillActivity> {
	@Select("SELECT * FROM seckill_activity WHERE id = #{id} FOR UPDATE")
	SeckillActivity selectForUpdate(Long id);

	@Select("""
			SELECT a.id FROM seckill_activity a WHERE a.activity_type = 1 AND a.end_time <= #{now}
			AND ((a.status = 1 AND NOT EXISTS (SELECT 1 FROM seckill_item si WHERE si.activity_id = a.id
			      AND si.item_type = 1 AND (si.reservation_id IS NULL OR si.stock_settled IS NULL)))
			    OR EXISTS (SELECT 1 FROM seckill_item si WHERE si.activity_id = a.id
			      AND si.item_type = 1 AND si.reservation_id IS NOT NULL AND si.stock_settled = FALSE))
			ORDER BY a.id
			""")
	List<Long> selectExpiredProductActivityIds(LocalDateTime now);
}




