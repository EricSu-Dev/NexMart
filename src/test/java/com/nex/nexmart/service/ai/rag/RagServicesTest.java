package com.nex.nexmart.service.ai.rag;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagServicesTest {
	private static final List<String> RULE_TITLES = List.of(
			"账号与个人资料", "商品与评价", "购物车与下单", "支付与订单超时",
			"发货与确认收货", "退货与退款", "优惠券与促销", "积分与签到",
			"限时秒杀", "人工客服", "商品搜索与分类筛选", "AI 搜索与继续筛选",
			"为你推荐与推荐理由", "领券中心与我的券包", "结算用券建议与取消返券", "我的订单与再次购买");

	@Test
	void splitsSixteenChaptersIntoBoundedUniqueChunks() throws IOException {
		List<RagChunk> chunks = new RagDocumentLoader().load();
		List<RuleSection> sections = sections();
		assertEquals(16, sections.size());
		assertEquals(RULE_TITLES, sections.stream().map(RuleSection::title).toList());
		assertTrue(sections.stream().allMatch(section -> section.content().length() <= 400));

		assertEquals(sections.size(), chunks.size());
		assertEquals(chunks.size(), chunks.stream().map(RagChunk::sourceKey).distinct().count());
		assertEquals(chunks.size(), chunks.stream().map(RagChunk::sourcePath).distinct().count());
		assertEquals(chunks.size(), chunks.stream().map(RagChunk::title).distinct().count());
		// 加载结果按 sourceKey 字典序排列，这里按章节序号逐一核对内容，不依赖返回顺序。
		for (int i = 0; i < sections.size(); i++) {
			RuleSection section = sections.get(i);
			// 加载器首章从序号 1 开始编号（初始空标题章节不产出块），原有 sourceKey 编号方式保持不变。
			String expectedKey = "nexmart-rules.md#" + (i + 1) + "-0";
			List<RagChunk> matched = chunks.stream().filter(chunk -> chunk.sourceKey().equals(expectedKey)).toList();
			assertEquals(1, matched.size(), expectedKey);
			RagChunk chunk = matched.getFirst();
			assertEquals(section.title(), chunk.title());
			assertEquals("rag/nexmart-rules.md#" + section.title(), chunk.sourcePath());
			assertEquals(section.content(), chunk.content());
			assertTrue(chunk.content().length() <= 400, chunk.title());
		}
		assertTrue(chunks.stream().anyMatch(chunk -> chunk.title().equals("支付与订单超时")
				&& chunk.content().contains("15 分钟")));
		assertTrue(chunks.stream().anyMatch(chunk -> chunk.title().equals("退货与退款")
				&& chunk.content().contains("7 天")));
	}

	@Test
	void packagedRulesResourceMatchesWorkspaceMarkdown() throws IOException {
		String packaged = new ClassPathResource("rag/nexmart-rules.md").getContentAsString(StandardCharsets.UTF_8);
		String workspace = Files.readString(Path.of("src/main/resources/rag/nexmart-rules.md"), StandardCharsets.UTF_8);
		assertEquals(normalize(workspace), normalize(packaged));
		assertEquals(new RagDocumentLoader().load().size(), sections().size());
	}

	@Test
	void customerServiceChapterUsesActualNavigationName() throws IOException {
		var chat = new RagDocumentLoader().load().stream()
				.filter(chunk -> "人工客服".equals(chunk.title())).findFirst().orElseThrow();
		var seed = seedRows().stream().filter(row -> "人工客服".equals(row.title())).findFirst().orElseThrow();

		assertTrue(chat.content().contains("「人工客服」"), chat.content());
		assertFalse(chat.content().contains("客服中心"), chat.content());
		assertTrue(seed.content().contains("「人工客服」"), seed.content());
		assertFalse(seed.content().contains("客服中心"), seed.content());
		assertFalse(seed.tags().contains("客服中心"), seed.tags());
	}

	@Test
	void keywordSeedStaysAlignedWithMarkdownChapters() throws IOException {
		List<RuleSection> sections = sections();
		List<SeedRow> rows = seedRows();
		assertEquals(16, rows.size());
		assertEquals(sections.stream().map(RuleSection::title).toList(), rows.stream().map(SeedRow::title).toList());
		for (int i = 0; i < rows.size(); i++) {
			SeedRow row = rows.get(i);
			RuleSection section = sections.get(i);
			assertFalse(row.content().isBlank(), row.title());
			assertTrue(section.content().length() > 0 && section.content().length() <= 400, row.title());
			// 规则章节与备用种子中的数字事实必须一致，防止只改一侧造成静默漂移。
			Matcher numbers = Pattern.compile("\\d+").matcher(row.content());
			while (numbers.find()) {
				assertTrue(section.content().contains(numbers.group()), row.title() + " 缺少数字事实 " + numbers.group());
			}
			// 备用种子的每个标签都必须能在该条标题或正文中命中，否则关键词评分永远不会为它计分。
			for (String tag : row.tags().split(",")) {
				assertTrue(row.title().contains(tag) || row.content().contains(tag), row.title() + " 标签无法命中: " + tag);
			}
		}
	}

	private List<RuleSection> sections() throws IOException {
		String markdown = new ClassPathResource("rag/nexmart-rules.md").getContentAsString(StandardCharsets.UTF_8)
				.replace("\r\n", "\n");
		List<RuleSection> sections = new ArrayList<>();
		String title = null;
		StringBuilder body = new StringBuilder();
		for (String line : markdown.split("\n")) {
			if (line.startsWith("## ")) {
				if (title != null) sections.add(new RuleSection(title, body.toString().trim()));
				title = line.substring(3).trim();
				body.setLength(0);
			} else if (title != null) {
				body.append(line).append('\n');
			}
		}
		if (title != null) sections.add(new RuleSection(title, body.toString().trim()));
		return sections;
	}

	private List<SeedRow> seedRows() throws IOException {
		String seed = new ClassPathResource("sql/ai_knowledge_seed.sql").getContentAsString(StandardCharsets.UTF_8);
		Matcher matcher = Pattern.compile("\\('([^']*)', '([^']*)', '([^']*)', '([^']*)', 1\\)").matcher(seed);
		List<SeedRow> rows = new ArrayList<>();
		while (matcher.find()) {
			rows.add(new SeedRow(matcher.group(1), matcher.group(2), matcher.group(3), matcher.group(4)));
		}
		return rows;
	}

	private static String normalize(String text) {
		return text.replace("\r\n", "\n").replace("\r", "\n");
	}

	private record RuleSection(String title, String content) { }

	private record SeedRow(String title, String category, String content, String tags) { }
}
