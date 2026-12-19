package com.nex.nexmart.model.vo.dashboard;

import lombok.Data;

@Data
public class ProductSalesStatsVO {
	private Long productId;
	private String productName;
	private Long quantity;      // 已支付订单中的销售件数
}
