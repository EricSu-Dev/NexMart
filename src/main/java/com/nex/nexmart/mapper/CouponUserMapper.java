package com.nex.nexmart.mapper;

import com.nex.nexmart.model.entity.coupon.CouponUser;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
* @author Eric
* @description 针对表【coupon_user(用户持有优惠券表)】的数据库操作Mapper
* @createDate 2026-04-08 21:10:29
* @Entity com.nex.nexmart.model.entity.coupon.CouponUser
*/
public interface CouponUserMapper extends BaseMapper<CouponUser> {
	long countByUserAndCoupon(@Param("userId") Long userId, @Param("couponId") Long couponId);

	/** 批量查询用户持有的多张券数量，每行两列：coupon_id, cnt */
	List<Map<String, Object>> countByUserAndCoupons(@Param("userId") Long userId, @Param("couponIds") List<Long> couponIds);

	/** 秒杀券消费幂等：按业务消息ID查询已发放记录 */
	CouponUser selectBySeckillMessageId(@Param("messageId") String messageId);

	/** 秒杀券发放写入：显式带上业务消息ID，配合唯一索引保证同一条消息只发一次 */
	int insertSeckillCouponUser(@Param("cu") CouponUser couponUser, @Param("messageId") String messageId);
}




