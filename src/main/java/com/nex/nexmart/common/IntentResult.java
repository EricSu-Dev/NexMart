package com.nex.nexmart.common;

import lombok.Data;

import java.util.List;

@Data
public class IntentResult {
	private List<String> intents;
	private String keyword;
	private String orderNo;
	private String orderQueryScope;
	private Integer orderStatus;
	private List<Integer> orderStatuses;
	private String orderQueryMode;
	private Long refundId;
	private boolean couponExpiresThisWeek;
	private Boolean knowledgeNeeded;
	private boolean classificationFailed;
	private boolean refundArrivalCount;
}
