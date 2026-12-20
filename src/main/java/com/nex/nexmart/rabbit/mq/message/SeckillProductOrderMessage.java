package com.nex.nexmart.rabbit.mq.message;

import lombok.Data;

@Data
public class SeckillProductOrderMessage {
	private String messageId;
	private Long userId;
	private Long seckillItemId;
	private Long activityId;
	private String reservationId;
	private Long skuId;
	private Long addressId;
}
