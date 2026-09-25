package com.nex.nexmart.mapper.base;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Param;
import com.nex.nexmart.model.entity.order.Payment;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface PaymentMapper extends BaseMapper<Payment> {
	@Select("SELECT * FROM payment WHERE order_id = #{orderId} FOR UPDATE")
	Payment selectForUpdateByOrderId(@Param("orderId") Long orderId);
}
