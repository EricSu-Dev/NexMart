package com.nex.nexmart.model.vo.dashboard;

import lombok.Data;

@Data
public class OrderStatusStatsVO {
	private Integer status;     // 订单状态：0取消 1待付款 2待发货 3待收货 4完成
	private Long orderCount;    // 该状态订单数
}
