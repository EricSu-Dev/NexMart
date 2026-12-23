package com.nex.nexmart.service.impl.home;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;

/**
 * 首页推荐的商品分类复购策略。
 * 高复购分类买完后仍保留已购商品在候选池，并加强该分类的偏好权重；
 * 耐用品分类买完后排除已购商品，并削弱该分类的偏好权重。
 */
@Component
public class CategoryRepurchasePolicy {

	public enum Tier {
		HIGH, MEDIUM, LOW
	}

	private static final Set<String> HIGH_REPURCHASE = Set.of(
			"食品零食", "方便速食", "饮品专区", "奶乳专区", "新鲜水果",
			"新鲜蔬菜", "米面粮油", "酒水专区", "个护清洁");

	private static final Set<String> LOW_REPURCHASE = Set.of("数码电子", "家居电器");

	private static final Map<Tier, Double> PURCHASE_FACTORS = Map.of(
			Tier.HIGH, 1.25,
			Tier.MEDIUM, 1.0,
			Tier.LOW, 0.25);

	public Tier tierOf(String categoryName) {
		if (categoryName == null) return Tier.MEDIUM;
		if (HIGH_REPURCHASE.contains(categoryName)) return Tier.HIGH;
		if (LOW_REPURCHASE.contains(categoryName)) return Tier.LOW;
		return Tier.MEDIUM;
	}

	/** 该分类买完后是否还允许推荐同一件商品 */
	public boolean keepsPurchased(Tier tier) {
		return tier == Tier.HIGH;
	}

	/** 该分类购买行为对偏好分的倍率 */
	public double purchaseWeightFactor(Tier tier) {
		return PURCHASE_FACTORS.get(tier);
	}
}