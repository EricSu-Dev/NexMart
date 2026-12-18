package com.nex.nexmart.service.ai.intent;

import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.common.constant.UserRoleConstants;
import com.nex.nexmart.model.entity.Category;
import com.nex.nexmart.service.intf.CategoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class CategoryIntentHandler implements AiIntentHandler {
	private final CategoryService categoryService;

	@Override
	public String intent() {
		return "query_category";
	}

	@Override
	public String handle(IntentResult intentResult, Long userId) {
		var names = categoryService.selectList(UserRoleConstants.ROLE_USER).stream()
				.map(Category::getName)
				.toList();
		return names.isEmpty() ? "商城当前暂无可浏览的商品分类。"
				: "商城当前可浏览的商品分类共 " + names.size() + " 个：" + String.join("、", names) + "。";
	}
}
