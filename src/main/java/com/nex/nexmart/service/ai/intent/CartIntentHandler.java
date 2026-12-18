package com.nex.nexmart.service.ai.intent;

import com.nex.nexmart.common.IntentResult;
import com.nex.nexmart.model.vo.CartVO;
import com.nex.nexmart.service.intf.CartItemService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import com.nex.nexmart.common.constant.ProductStatusConstant;
import java.util.Comparator;
import java.util.Objects;

@Component
@RequiredArgsConstructor
public class CartIntentHandler implements AiIntentHandler {
	private static final int DISPLAY_LIMIT = 12;

	private final CartItemService cartItemService;

	@Override
	public String intent() {
		return "query_cart";
	}

	@Override
	public String handle(IntentResult intentResult, Long userId) {
		var items = cartItemService.listCart(userId);
		if (items.isEmpty()) return "你的购物车现在是空的。";

		long problemCount = items.stream().filter(item -> problem(item) != null).count();
		var ordered = items.stream().sorted(Comparator.comparing(item -> problem(item) == null)).toList();
		StringBuilder answer = new StringBuilder("你的购物车有 ").append(items.size()).append(" 条商品记录，其中 ")
				.append(problemCount).append(" 条需要注意。");
		for (CartVO item : ordered.subList(0, Math.min(DISPLAY_LIMIT, ordered.size()))) {
			answer.append("\n- ").append(StringUtils.hasText(item.getProductName()) ? item.getProductName() : "商品已不存在");
			if (StringUtils.hasText(item.getSpecName())) answer.append(" · ").append(item.getSpecName());
			answer.append(" × ").append(item.getQuantity());
			String problem = problem(item);
			if (problem != null) answer.append("，").append(problem);
			if (item.getPrice() != null && item.getDiscountedPrice() != null
					&& item.getPrice().compareTo(item.getDiscountedPrice()) > 0) {
				answer.append("，当前促销价 ").append(item.getDiscountedPrice()).append(" 元/件，标价 ")
						.append(item.getPrice()).append(" 元/件");
			}
		}
		if (items.size() > DISPLAY_LIMIT) {
			answer.append("\n优先展示需要注意的商品，共展示 ").append(DISPLAY_LIMIT).append(" 条，全部商品可在购物车查看。");
		}
		return answer.toString();
	}

	private static String problem(CartVO item) {
		if (item.getProductStatus() == null) return "商品已不存在";
		if (Objects.equals(item.getProductStatus(), ProductStatusConstant.UNLISTED)) return "商品已下架";
		if (Boolean.TRUE.equals(item.getSpecMissing())) return "商品规格已失效";
		Integer totalStock = item.getStock();
		Integer specStock = item.getSpecId() == null ? null : item.getSpecStock();
		if (Objects.equals(item.getProductStatus(), ProductStatusConstant.SOLD_OUT)
				|| (totalStock != null && totalStock <= 0)
				|| (specStock != null && specStock <= 0)) return "商品或规格已售空";
		if (totalStock == null || (item.getSpecId() != null && specStock == null)) return "库存暂不可核实";
		int stock = item.getSpecId() == null ? totalStock : Math.min(totalStock, specStock);
		if (item.getQuantity() != null && stock < item.getQuantity()) return "库存不足，目前剩余 " + stock + " 件";
		return null;
	}
}
