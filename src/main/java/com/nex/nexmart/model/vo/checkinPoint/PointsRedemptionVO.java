package com.nex.nexmart.model.vo.checkinPoint;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

public record PointsRedemptionVO(int balance, List<Option> options) {

	public record Option(Long itemId, String couponName, BigDecimal discountAmount, BigDecimal discountRate,
	                     int pointsCost, int missingPoints, boolean redeemable, String couponBlocker,
	                     LocalDateTime receiveStart) {}
}
