package com.nex.nexmart.model.dto.order;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Data;

import java.util.List;
import java.util.Map;

@Data
public class OrderPreviewDTO {
	@NotEmpty(message = "请选择商品")
	private List<@NotNull(message = "购物车条目ID不能为空") @Positive Long> cartItemIds;
	@Positive
	private Long orderUserCouponId;              // 秒杀订单券，可为null
	private Map<@Positive Long, @NotNull @Positive Long> productCouponMap; // key=cartItemId, value=userCouponId
}
