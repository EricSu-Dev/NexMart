package com.nex.nexmart.common;

import lombok.Data;

import java.util.List;

@Data
public class IntentResult {
	private List<String> intents;
	private String keyword;
	private String orderNo;
	private Boolean knowledgeNeeded;
	private boolean classificationFailed;
}
