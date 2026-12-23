package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 随应用打包的商品搜索别名配置（纯文本词条，不支持正则）。
 * 解析策略：资源缺失或格式错误时降级为空配置；同一规范词重复出现时合并别名；
 * 同一别名指向多个规范词或与规范词同名时视为歧义并禁用该别名。
 */
final class ProductSearchAliasConfig {
	private static final Logger log = LoggerFactory.getLogger(ProductSearchAliasConfig.class);
	static final String RESOURCE = "/ai-search/product-search-aliases.json";
	private static final int MAX_ENTRIES = 20;
	private static final int MAX_ALIASES_PER_ENTRY = 6;
	private static final int MAX_CANONICAL_LENGTH = 20;
	private static final int MAX_ALIAS_LENGTH = 10;
	private static final int MIN_ALIAS_LENGTH = 2;
	private static final int MAX_CATEGORY_LENGTH = 20;
	private static final int MAX_EXAMPLE_LENGTH = 30;
	private static final ObjectMapper JSON = new ObjectMapper()
			.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
	private static final ProductSearchAliasConfig EMPTY = new ProductSearchAliasConfig(List.of());

	private final List<Entry> entries;

	private ProductSearchAliasConfig(List<Entry> entries) {
		this.entries = List.copyOf(entries);
	}

	static ProductSearchAliasConfig empty() {
		return EMPTY;
	}

	static ProductSearchAliasConfig defaultConfig() {
		return Holder.INSTANCE;
	}

	static ProductSearchAliasConfig load(InputStream input) {
		if (input == null) {
			log.warn("AI 搜索别名配置缺失，按空配置运行");
			return EMPTY;
		}
		try (input) {
			return parse(new String(input.readAllBytes(), StandardCharsets.UTF_8));
		} catch (Exception error) {
			log.warn("AI 搜索别名配置读取失败，按空配置运行: {}", error.getClass().getSimpleName());
			return EMPTY;
		}
	}

	static ProductSearchAliasConfig parse(String json) {
		if (json == null || json.isBlank()) {
			log.warn("AI 搜索别名配置为空，按空配置运行");
			return EMPTY;
		}
		RawConfig raw;
		try {
			raw = JSON.readValue(json, RawConfig.class);
		} catch (Exception error) {
			log.warn("AI 搜索别名配置格式错误，按空配置运行: {}", error.getClass().getSimpleName());
			return EMPTY;
		}
		if (raw == null || raw.entries() == null) return EMPTY;

		// 先按规范词合并重复词条，保持首次出现的顺序。
		Map<String, MergedEntry> merged = new LinkedHashMap<>();
		for (RawEntry item : raw.entries()) {
			if (item == null) continue;
			String canonical = clean(item.canonical(), MAX_CANONICAL_LENGTH);
			if (canonical == null) continue;
			String key = canonical.toLowerCase(Locale.ROOT);
			MergedEntry entry = merged.computeIfAbsent(key, ignored -> new MergedEntry(canonical));
			if (entry.categoryName == null) entry.categoryName = clean(item.categoryName(), MAX_CATEGORY_LENGTH);
			if (entry.example == null) entry.example = clean(item.example(), MAX_EXAMPLE_LENGTH);
			if (item.aliases() != null) {
				for (String aliasItem : item.aliases()) {
					String alias = clean(aliasItem, MAX_ALIAS_LENGTH);
					if (alias == null || codePoints(alias) < MIN_ALIAS_LENGTH) continue;
					entry.aliases.add(alias);
				}
			}
		}

		// 统计别名归属；指向多个规范词或与任一规范词同名的别名视为歧义。
		Map<String, Set<String>> owners = new LinkedHashMap<>();
		Map<String, String> originalAliases = new LinkedHashMap<>();
		Set<String> canonicalKeys = new HashSet<>(merged.keySet());
		for (Map.Entry<String, MergedEntry> entry : merged.entrySet()) {
			for (String alias : entry.getValue().aliases) {
				String aliasKey = alias.toLowerCase(Locale.ROOT);
				owners.computeIfAbsent(aliasKey, ignored -> new LinkedHashSet<>()).add(entry.getKey());
				originalAliases.putIfAbsent(aliasKey, alias);
			}
		}
		Set<String> ambiguous = new HashSet<>();
		for (Map.Entry<String, Set<String>> owner : owners.entrySet()) {
			if (owner.getValue().size() > 1 || canonicalKeys.contains(owner.getKey())) ambiguous.add(owner.getKey());
		}
		if (!ambiguous.isEmpty()) log.warn("AI 搜索别名配置存在 {} 个歧义别名，已禁用", ambiguous.size());

		List<Entry> result = new ArrayList<>();
		for (MergedEntry entry : merged.values()) {
			LinkedHashSet<String> aliases = new LinkedHashSet<>();
			for (String alias : entry.aliases) {
				String aliasKey = alias.toLowerCase(Locale.ROOT);
				if (ambiguous.contains(aliasKey)) continue;
				aliases.add(alias);
				if (aliases.size() == MAX_ALIASES_PER_ENTRY) break;
			}
			if (aliases.isEmpty()) continue;
			result.add(new Entry(entry.canonical, List.copyOf(aliases), entry.categoryName, entry.example));
			if (result.size() == MAX_ENTRIES) break;
		}
		return result.isEmpty() ? EMPTY : new ProductSearchAliasConfig(result);
	}

	List<Entry> entries() {
		return entries;
	}

	/** 按运行时分类名称解析 ID；分类不存在或重名时不猜测，返回 null。 */
	Long categoryIdOf(Entry entry, Map<Long, String> categories) {
		if (entry == null || entry.categoryName() == null || categories == null) return null;
		List<Long> ids = categories.entrySet().stream()
				.filter(item -> entry.categoryName().equals(item.getValue()))
				.map(Map.Entry::getKey)
				.toList();
		return ids.size() == 1 ? ids.getFirst() : null;
	}

	private static String clean(String value, int maxLength) {
		if (value == null) return null;
		String text = value.strip();
		if (text.isEmpty() || codePoints(text) > maxLength) return null;
		if (text.indexOf('"') >= 0 || text.indexOf('\\') >= 0) return null;
		for (int i = 0; i < text.length(); i++) {
			if (Character.isISOControl(text.charAt(i))) return null;
		}
		return text;
	}

	private static int codePoints(String text) {
		return text.codePointCount(0, text.length());
	}

	private static final class Holder {
		private static final ProductSearchAliasConfig INSTANCE = loadResource();

		private static ProductSearchAliasConfig loadResource() {
			InputStream stream = ProductSearchAliasConfig.class.getResourceAsStream(RESOURCE);
			return stream == null ? load((InputStream) null) : load(stream);
		}
	}

	private static final class MergedEntry {
		private final String canonical;
		private final LinkedHashSet<String> aliases = new LinkedHashSet<>();
		private String categoryName;
		private String example;

		private MergedEntry(String canonical) {
			this.canonical = canonical;
		}
	}

	@JsonIgnoreProperties(ignoreUnknown = true)
	private record RawConfig(List<RawEntry> entries) {}

	@JsonIgnoreProperties(ignoreUnknown = true)
	private record RawEntry(String canonical, List<String> aliases, String categoryName, String example) {}

	record Entry(String canonical, List<String> aliases, String categoryName, String example) {
		Entry {
			aliases = List.copyOf(aliases);
		}
	}
}