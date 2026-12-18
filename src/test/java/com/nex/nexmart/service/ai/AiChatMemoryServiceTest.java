package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagHit;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class AiChatMemoryServiceTest {
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final Owner MAIN = new Owner(7L, 31L);

	@Test
	void wireHistoryKeepsTransitionTurnsAndMergesOldSummaryWithOnlyTheNextBatch() throws Exception {
		try (var f = new Fixture(true)) {
			f.checkWindow(0, 1, null);
			f.checkWindow(10, 1, null);
			f.checkWindow(11, 1, null);
			f.checkWindow(14, 1, null);
			assertEquals(0, f.summaryRequests.size());
			assertNull(f.db.state(MAIN).through);
			assertEquals(1, f.jobs.size());
			f.drain();
			assertEquals(f.db.messageId(MAIN, 5), f.db.state(MAIN).through);
			f.checkBatch(0, 1, null);
			String first = f.summaryInput(0);
			assertTrue(first.contains("3000"));
			assertTrue(first.contains("ThinkPadX1"));
			for (String privateOrOldFact : List.of("张三", "138-0013-8000", "NX202612170001", "实际到账")) {
				assertFalse(first.contains(privateOrOldFact), first);
			}
			assertEquals("通勤用 ThinkPadX1，用户预算上限 3000 元。", f.db.state(MAIN).summary);

			f.checkWindow(15, 6, "预算上限 3000");
			f.checkWindow(16, 6, "预算上限 3000");
			f.checkWindow(19, 6, "预算上限 3000");
			f.drain();
			assertEquals(f.db.messageId(MAIN, 10), f.db.state(MAIN).through);
			f.checkBatch(1, 6, "预算上限 3000");
			assertTrue(f.summaryInput(1).contains("预算改为 2500 元"));
			assertTrue(f.summaryInput(1).contains("取消预算限制"));
			f.checkWindow(20, 11, "已取消预算限制");
			f.drain();
			assertEquals(2, f.summaryRequests.size());
			assertEquals(42, f.db.recent(MAIN, 100).size());
			assertEquals(8, f.saves.size());
			assertTrue(f.saves.stream().allMatch(text -> text.equals("正常回答")));
		}
	}

	@Test
	void keepsBudgetChangesAtTheEndOf368And500CharacterQuestions() throws Exception {
		for (int length : List.of(368, 500)) {
			try (var f = new Fixture(true)) {
				String prefix = "第04轮 ";
				String change = "，取消预算限制";
				String question = prefix + "通".repeat(length - prefix.length() - change.length()) + change;
				assertEquals(length, question.length());
				f.questions.put(4, question);
				f.checkWindow(14, 1, null);
				f.drain();
				f.checkBatch(0, 1, null);
				assertTrue(f.summaryInput(0).contains("【用户】" + question),
						"摘要模型必须收到完整的第 4 轮，长度为 " + length);
				f.checkWindow(15, 6, "已取消预算限制");
				assertFalse(f.chatRequests.getLast().path("messages").get(1).path("content").asText().contains("3000"));
				f.drain();
				assertEquals(1, f.summaryRequests.size());
			}
		}
	}

	@Test
	void backlogHidesStaleBudgetAndCatchupRestoresSummaryAfterRetry() throws Exception {
		try (var f = new Fixture(true)) {
			var other = new Owner(8L, 32L);
			f.db.create(other);
			for (int round = 1; round <= 50; round++) {
				f.seed(MAIN, round);
				f.db.append(other, "其他用户的问句", "另一个会话的回答");
			}
			assertTrue(f.db.messageId(MAIN, 2) - f.db.messageId(MAIN, 1) > 2);
			f.checkWindow(50, 36, null);
			f.drain();
			f.checkBatch(0, 1, null);
			long initialThrough = f.db.messageId(MAIN, 5);
			assertEquals(initialThrough, f.db.state(MAIN).through);
			assertTrue(f.db.state(MAIN).summary.contains("预算上限 3000"));

			f.summaryFailure = "http";
			f.checkWindow(51, 37, null);
			assertFalse(f.chatRequests.getLast().path("messages").toString().contains("预算上限 3000"));
			f.drain();
			assertEquals(initialThrough, f.db.state(MAIN).through);
			f.checkBatch(1, 6, "预算上限 3000");

			f.summaryFailure = "";
			for (int savedRounds = 52; savedRounds <= 59; savedRounds++) {
				f.checkWindow(savedRounds, savedRounds - 14, null);
				f.drain();
			}
			f.checkBatch(2, 6, "预算上限 3000");
			for (int batch = 3; batch <= 9; batch++) f.checkBatch(batch, 6 + (batch - 2) * 5, "已取消预算限制");
			assertEquals(f.db.messageId(MAIN, 45), f.db.state(MAIN).through);
			assertEquals(10, f.summaryRequests.size());
			f.checkWindow(60, 46, "已取消预算限制");
			assertFalse(f.chatRequests.getLast().path("messages").toString().contains("预算上限 3000"));
			f.drain();
			f.checkBatch(10, 46, "已取消预算限制");
			assertEquals(11, f.summaryRequests.size());
		}
	}

	@Test
	void injectsSummaryAtThirtyButNotThirtyOneUncoveredMessages() throws Exception {
		try (var f = new Fixture(true)) {
			f.seed(MAIN, 20);
			long through = f.db.messageId(MAIN, 5);
			f.db.state(MAIN).through = through;
			f.db.state(MAIN).summary = "预算上限 3000";
			List<AiMessage> before = f.db.recent(MAIN, 30);
			assertEquals(31, f.memory.read(MAIN.user(), MAIN.session()).size());
			assertTrue(f.memory.read(MAIN.user(), MAIN.session()).getFirst().getText().contains("预算上限 3000"));

			f.db.state(MAIN).messages.add(f.db.message(1, "单条旧用户原文"));
			assertEquals(List.of("正常回答", "[DONE]"), f.ask(MAIN, "下一轮"));
			var wire = f.chatRequests.getLast().path("messages");
			assertEquals(32, wire.size());
			assertEquals(before.get(1).getContent(), wire.get(1).path("content").asText());
			assertEquals("单条旧用户原文", wire.get(30).path("content").asText());
			assertEquals("下一轮", wire.get(31).path("content").asText());
			assertEquals(through, f.db.state(MAIN).through);
		}
	}

	@Test
	void redactsAddressAndPaymentCredentialsFromEverySummaryBoundary() throws Exception {
		try (var f = new Fixture(true)) {
			f.questions.put(6, "第06轮 选通勤本，收货地址是青禾市春风区云栖花园，支付密码:Demo_5319，预算 4200 元");
			f.questions.put(7, "第07轮 请寄到北松市晨曦区翠湖小区，优先轻薄");
			f.questions.put(8, "第08轮 如何修改支付密码？");
			f.seed(MAIN, 19);
			f.db.state(MAIN).through = f.db.messageId(MAIN, 5);
			f.db.state(MAIN).summary = "通勤用 ThinkPadX1 收货地址是远岚市新桥区松涛公寓，支付口令为Old_demo29，保留轻薄偏好";
			f.summaryPrefix = "请寄到晴湾市长青区月桂花园，支付密码是New_demo72，";
			assertEquals(List.of("正常回答", "[DONE]"), f.ask(MAIN, "继续比较"));
			f.drain();
			assertEquals(1, f.summaryRequests.size());
			String input = f.summaryInput(0);
			String stored = f.db.state(MAIN).summary;
			String assistantInput = f.chatRequests.getLast().path("messages").get(1).path("content").asText();
			for (String secret : List.of("青禾市春风区云栖花园", "北松市晨曦区翠湖小区", "Demo_5319",
					"远岚市新桥区松涛公寓", "Old_demo29", "晴湾市长青区月桂花园", "New_demo72")) {
				assertFalse(input.contains(secret), "摘要请求中保留了测试敏感内容");
				assertFalse(stored.contains(secret), "拟写入摘要中保留了测试敏感内容");
				assertFalse(assistantInput.contains(secret), "复用旧摘要时保留了测试敏感内容");
			}
			for (String useful : List.of("选通勤本", "预算 4200 元", "优先轻薄", "如何修改支付密码？",
					"通勤用 ThinkPadX1", "保留轻薄偏好")) {
				assertTrue(input.contains(useful), useful);
			}
		}
	}

	@Test
	void legacyLongHistoryAdvancesOnlyTheOldestBatchAndSurvivesAServiceRestart() throws Exception {
		try (var f = new Fixture(true)) {
			f.seed(MAIN, 50);
			f.checkWindow(50, 36, null);
			f.drain();
			f.checkBatch(0, 1, null);
			assertEquals(f.db.messageId(MAIN, 5), f.db.state(MAIN).through);
			var restarted = new AiChatMemoryService(f.persistence, new AiChatMemoryStore(f.db), f.client, true, f.jobs::add);
			var window = restarted.read(MAIN.user(), MAIN.session());
			assertEquals(f.question(37), window.getFirst().getText());
			assertEquals(30, window.size());
			assertTrue(window.stream().noneMatch(message -> message.getText().contains("较早会话摘要")));
			assertTrue(restarted.read(8L, MAIN.session()).isEmpty());
			var other = new Owner(7L, 32L);
			f.db.create(other);
			f.db.append(other, "另一个会话的耳机", "另一个会话的回复");
			assertEquals(List.of("另一个会话的耳机", "另一个会话的回复"),
					restarted.read(other.user(), other.session()).stream().map(Message::getText).toList());
			assertFalse(restarted.read(MAIN.user(), MAIN.session()).stream()
					.anyMatch(message -> message.getText().contains("另一个会话")));

			var handoffModel = ChatClient.create(prompt -> {
				try {
					var excerpts = JSON.readTree(prompt.getUserMessage().getText());
					assertEquals(10, excerpts.size());
					assertEquals(f.question(47), excerpts.get(0).path("text").asText());
					assertFalse(excerpts.toString().contains("较早会话摘要"));
				} catch (IOException e) {
					throw new AssertionError(e);
				}
				return new ChatResponse(List.of(new Generation(new AssistantMessage("转人工草稿"))));
			});
			assertTrue(new AiHandoffService(f.persistence, null, null, handoffModel, JSON)
					.prepare(MAIN.user(), MAIN.session(), null, null).content().contains("转人工草稿"));
			assertEquals(List.of(10), f.recentLimits);
		}
	}

	@Test
	void disabledSummaryNeverQueriesNewColumnsAndKeepsLegacyWindow() throws Exception {
		try (var f = new Fixture(false)) {
			f.seed(MAIN, 14);
			f.checkWindow(14, 5, null);
			assertEquals(List.of(20), f.recentLimits);
			assertEquals(0, f.db.reads);
			assertEquals(0, f.db.writes);
			assertTrue(f.summaryRequests.isEmpty());
			assertTrue(f.jobs.isEmpty());
		}
	}

	@Test
	void failedEmptyAndTruncatedSummariesLeaveHistoryUsableAndRetryAtNextSave() throws Exception {
		try (var f = new Fixture(true)) {
			f.seed(MAIN, 14);
			for (String failure : List.of("http", "blank", "truncated", "timeout")) {
				f.summaryFailure = failure;
				assertEquals(List.of("正常回答", "[DONE]"), f.ask(MAIN, "完整回复" + failure));
				f.drain();
				assertNull(f.db.state(MAIN).through);
				assertEquals(30, f.memory.read(MAIN.user(), MAIN.session()).size());
			}
			f.summaryFailure = "";
			f.ask(MAIN, "完整回复后允许重新摘要");
			f.drain();
			assertEquals(5, f.summaryRequests.size());
			assertEquals(f.db.messageId(MAIN, 5), f.db.state(MAIN).through);
			for (int attempt = 0; attempt < 5; attempt++) f.checkBatch(attempt, 1, null);
		}
	}

	@Test
	void concurrentSavesShareOneActiveBatchAndAnOldResultCannotOverwriteNewProgress() throws Exception {
		try (var f = new Fixture(true)) {
			f.seed(MAIN, 14);
			f.ask(MAIN, "达到压缩门槛");
			f.pauseSummary();
			Thread job = Thread.startVirtualThread(f.jobs.remove());
			assertTrue(f.summaryEntered.await(4, TimeUnit.SECONDS));
			assertEquals(List.of("正常回答", "[DONE]"), f.ask(MAIN, "另一轮已提交"));
			assertTrue(f.jobs.isEmpty());
			assertEquals(1, f.summaryRequests.size());
			// 模拟另一实例已经用同一旧进度推进，迟到的结果应失去更新资格。
			assertTrue(new AiChatMemoryStore(f.db).advance(MAIN.user(), MAIN.session(), null,
					f.db.messageId(MAIN, 5), "已提交的新结果"));
			f.releaseSummary.countDown();
			job.join(4_000);
			assertFalse(job.isAlive());
			assertEquals("已提交的新结果", f.db.state(MAIN).summary);
			assertEquals(1, f.summaryRequests.size());
			assertEquals(1, f.db.rejectedWrites);
		}
	}

	@Test
	void deletingSessionDuringGenerationDoesNotRecreateItOrWriteIntoAnotherSession() throws Exception {
		try (var f = new Fixture(true)) {
			f.seed(MAIN, 14);
			f.ask(MAIN, "达到压缩门槛");
			f.pauseSummary();
			Thread job = Thread.startVirtualThread(f.jobs.remove());
			assertTrue(f.summaryEntered.await(4, TimeUnit.SECONDS));
			var other = new Owner(7L, 32L);
			f.db.create(other);
			f.db.delete(MAIN);
			f.releaseSummary.countDown();
			job.join(4_000);
			assertFalse(job.isAlive());
			assertTrue(f.memory.read(MAIN.user(), MAIN.session()).isEmpty());
			assertNull(f.db.state(other).through);
			assertEquals(1, f.db.rejectedWrites);
		}
	}

	@Test
	void toolReentryAndLocalFallbackReuseOneHistoryLoadAndScheduleOnlyAfterCompleteSave() throws Exception {
		try (var f = new Fixture(true)) {
			f.seed(MAIN, 14);
			f.useTool = true;
			assertEquals(List.of("正常回答", "[DONE]"), f.ask(MAIN, "查购物车"));
			assertEquals(2, f.chatRequests.size());
			assertEquals(1, f.db.reads);
			assertEquals(1, f.saves.size());
			assertEquals(1, f.jobs.size());
			f.drain();
			assertEquals(1, f.summaryRequests.size());

			f.failChat = true;
			int reads = f.db.reads;
			var local = f.ask(MAIN, "怎么查退款进度");
			assertTrue(String.join("", local).contains("订单售后页面"));
			assertEquals("[DONE]", local.getLast());
			assertEquals(reads + 1, f.db.reads);
			f.drain();
			assertEquals(1, f.summaryRequests.size());

			f.useTool = false;
			f.failChat = false;
			f.truncateChat = true;
			assertEquals("[ERROR]", f.ask(MAIN, "不完整的回答").getLast());
			assertTrue(f.jobs.isEmpty());
			assertEquals(2, f.saves.size());
		}
	}

	private record Owner(Long user, Long session) {}

	private static final class Fixture implements AutoCloseable {
		final MemoryJdbc db = new MemoryJdbc();
		final ConcurrentLinkedQueue<Runnable> jobs = new ConcurrentLinkedQueue<>();
		final List<String> saves = new CopyOnWriteArrayList<>();
		final List<Integer> recentLimits = new CopyOnWriteArrayList<>();
		final List<JsonNode> chatRequests = new CopyOnWriteArrayList<>();
		final List<JsonNode> summaryRequests = new CopyOnWriteArrayList<>();
		final Map<Integer, String> questions = new HashMap<>();
		final CountDownLatch summaryEntered = new CountDownLatch(1);
		final CountDownLatch releaseSummary = new CountDownLatch(1);
		final HttpServer server;
		final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
		final ChatClient client;
		final AiChatPersistenceService persistence;
		final AiChatMemoryService memory;
		final AiChatService chat;
		volatile String summaryFailure = "";
		volatile String summaryPrefix = "";
		volatile boolean pauseSummary;
		volatile boolean useTool;
		volatile boolean failChat;
		volatile boolean truncateChat;

		Fixture(boolean enabled) throws IOException {
			db.create(MAIN);
			server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.setExecutor(workers);
			server.createContext("/v1/chat/completions", exchange -> {
				try (exchange) {
					var request = JSON.readTree(exchange.getRequestBody());
					var messages = request.path("messages");
					boolean summary = messages.get(0).path("content").asText().startsWith("你为 NexMart 整理会话记忆");
					if (summary) summaryRequests.add(request);
					else chatRequests.add(request);
					if (summary ? summaryFailure.equals("http") : failChat) {
						exchange.sendResponseHeaders(503, -1);
						return;
					}
					exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
					exchange.sendResponseHeaders(200, 0);
					OutputStream out = exchange.getResponseBody();
					if (summary) {
						if (pauseSummary) {
							summaryEntered.countDown();
							try { releaseSummary.await(5, TimeUnit.SECONDS); }
							catch (InterruptedException e) { Thread.currentThread().interrupt(); }
						}
						String text = messages.get(1).path("content").asText().contains("取消预算限制")
								? "通勤用 ThinkPadX1，用户已取消预算限制。" : "通勤用 ThinkPadX1，用户预算上限 3000 元。";
						String result = summaryPrefix + "收件人李四，手机号 138 0013 8000，" + text;
						content(out, summaryFailure.equals("blank") ? " " : result);
						if (summaryFailure.equals("truncated")) return;
						if (summaryFailure.equals("timeout")) {
							AiToolCallingHttpTest.chunk(out, "{\"content\":\"\"}", null);
							try { releaseSummary.await(5, TimeUnit.SECONDS); }
							catch (InterruptedException e) { Thread.currentThread().interrupt(); }
							return;
						}
						AiToolCallingHttpTest.chunk(out, "{}", "stop");
					} else if (useTool && !messages.toString().contains("\"role\":\"tool\"")) {
						AiToolCallingHttpTest.chunk(out, """
								{"role":"assistant","tool_calls":[{"index":0,"id":"cart_1","type":"function",
								"function":{"name":"shopping_cart","arguments":"{}"}}]}
								""", null);
						AiToolCallingHttpTest.chunk(out, "{}", "tool_calls");
					} else {
						content(out, "正常回答");
						if (truncateChat) return;
						AiToolCallingHttpTest.chunk(out, "{}", "stop");
					}
					out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
				}
			});
			server.start();
			client = SpringAiOpenAiCompatibilityTest.configuredClient(
					"http://127.0.0.1:" + server.getAddress().getPort(), 2_000, 2_000);
			persistence = new AiChatPersistenceService(null, null, null) {
				@Override public List<AiMessage> loadRecent(Long user, Long session, int limit) {
					recentLimits.add(limit);
					return db.recent(new Owner(user, session), limit);
				}
				@Override public void saveTurn(Long user, Long session, String question, String answer) {
					db.append(new Owner(user, session), question, answer);
					saves.add(answer);
				}
			};
			memory = new AiChatMemoryService(persistence, new AiChatMemoryStore(db), client, enabled, jobs::add);
			var rag = new RagRetrievalService(null, null) {
				@Override public RagSearchResult searchForAnswer(String query, int limit) {
					return RagSearchResult.fromHits(List.of(new RagHit(
							new RagChunk("refund", "退货与退款", "test.md", 0, "请在订单售后页面查看。"), 1)));
				}
			};
			chat = new AiChatService(client, new AiKnowledgeService(null), null, null, rag,
					new AiIntentClassifier(client, JSON), persistence, memory, List.of());
		}

		void pauseSummary() { pauseSummary = true; }

		void drain() {
			Runnable job;
			while ((job = jobs.poll()) != null) job.run();
		}

		List<String> ask(Owner owner, String question) {
			return chat.chatEvents(owner.user(), owner.session(), question, null, null, null, true)
					.filter(event -> event.text() != null).map(AiChatService.ChatEvent::text)
					.collectList().block(Duration.ofSeconds(8));
		}

		String question(int round) {
			if (questions.containsKey(round)) return questions.get(round);
			String prefix = "第%02d轮 ".formatted(round);
			return switch (round) {
				case 1 -> prefix + "通勤用 ThinkPadX1，预算 3000 元，收件人张三，手机 138-0013-8000，订单号 NX202612170001";
				case 7 -> prefix + "预算改为 2500 元";
				case 9 -> prefix + "取消预算限制";
				default -> prefix + "比较通勤笔记本";
			};
		}

		void seed(Owner owner, int rounds) {
			for (int round = db.recent(owner, Integer.MAX_VALUE).size() / 2 + 1; round <= rounds; round++) {
				db.append(owner, question(round), "旧助手声称实际到账 第" + round + "轮");
			}
		}

		void checkWindow(int savedRounds, int firstRound, String summary) {
			drain();
			seed(MAIN, savedRounds);
			List<AiMessage> expected = db.recent(MAIN, (savedRounds - firstRound + 1) * 2);
			assertEquals(List.of("正常回答", "[DONE]"), ask(MAIN, question(savedRounds + 1)));
			var messages = chatRequests.getLast().path("messages");
			assertEquals("system", messages.get(0).path("role").asText());
			assertTrue(messages.get(0).path("content").asText().contains("当前问题和最新用户原话优先"));
			int offset = 1;
			if (summary != null) {
				assertEquals("user", messages.get(offset).path("role").asText());
				assertTrue(messages.get(offset++).path("content").asText().contains(summary));
			}
			assertEquals(expected.size() + offset + 1, messages.size());
			for (AiMessage row : expected) {
				assertEquals(row.getRole() == 1 ? "user" : "assistant", messages.get(offset).path("role").asText());
				assertEquals(row.getContent(), messages.get(offset++).path("content").asText());
			}
			assertEquals("user", messages.get(offset).path("role").asText());
			String actualQuestion = messages.get(offset).path("content").asText();
			assertEquals(question(savedRounds + 1), actualQuestion.split("\n\n【参考数据】\n", 2)[0]);
		}

		String summaryInput(int index) {
			return summaryRequests.get(index).path("messages").get(1).path("content").asText();
		}

		void checkBatch(int requestIndex, int first, String previous) {
			var request = summaryRequests.get(requestIndex);
			assertTrue(request.path("stream").asBoolean());
			assertFalse(request.hasNonNull("tools"));
			assertEquals(2, request.path("messages").size());
			String input = summaryInput(requestIndex);
			if (previous != null) assertTrue(input.contains(previous));
			var matcher = java.util.regex.Pattern.compile("【用户】第(\\d+)轮").matcher(input);
			var found = new ArrayList<Integer>();
			while (matcher.find()) found.add(Integer.parseInt(matcher.group(1)));
			assertEquals(IntStream.range(first, first + 5).boxed().toList(), found, input);
		}

		private void content(OutputStream out, String text) throws IOException {
			AiToolCallingHttpTest.chunk(out, JSON.createObjectNode().put("role", "assistant").put("content", text).toString(), null);
		}

		@Override public void close() {
			releaseSummary.countDown();
			server.stop(0);
			workers.shutdownNow();
		}
	}

	/** 执行真实 Store 的参数与结果映射。查询及更新语义由内存替身执行。 */
	private static final class MemoryJdbc extends JdbcTemplate {
		private final Map<Owner, State> sessions = new HashMap<>();
		private long nextId;
		int reads;
		int writes;
		int rejectedWrites;

		synchronized void create(Owner owner) { sessions.put(owner, new State()); }
		synchronized void delete(Owner owner) { sessions.remove(owner); }
		synchronized State state(Owner owner) { return sessions.get(owner); }
		synchronized Long messageId(Owner owner, int round) { return state(owner).messages.get(round * 2 - 1).getId(); }
		synchronized List<AiMessage> recent(Owner owner, int limit) {
			var state = sessions.get(owner);
			if (state == null) return List.of();
			return state.messages.reversed().stream().limit(limit).toList().reversed();
		}
		synchronized void append(Owner owner, String question, String answer) {
			var state = sessions.get(owner);
			assertNotNull(state, "不得创建或写入其他用户的会话");
			state.messages.add(message(1, question));
			state.messages.add(message(2, answer));
		}

		private AiMessage message(int role, String content) {
			var row = new AiMessage();
			row.setId(++nextId);
			row.setRole(role);
			row.setContent(content);
			return row;
		}

		@Override public synchronized <T> T query(String sql, ResultSetExtractor<T> extractor, Object... args) {
			reads++;
			assertTrue(sql.contains("WHERE s.user_id = ? AND s.id = ?"));
			assertTrue(sql.contains("m.session_id = s.id AND m.id > COALESCE(s.summary_through_message_id, 0)"));
			int limit = (int) args[2];
			boolean oldestFirst = sql.contains("ORDER BY m.id ASC");
			assertTrue(oldestFirst || sql.contains("ORDER BY m.id DESC"));
			assertEquals(oldestFirst ? 30 : 31, limit);
			var snapshot = sessions.get(new Owner((Long) args[0], (Long) args[1]));
			var rows = new ArrayList<AiMessage>();
			if (snapshot != null) {
				var source = oldestFirst ? snapshot.messages : snapshot.messages.reversed();
				source.stream().filter(row -> snapshot.through == null || row.getId() > snapshot.through)
						.limit(limit).forEach(rows::add);
				if (rows.isEmpty()) rows.add(null); // LEFT JOIN 仍返回会话
			}
			var index = new int[]{-1};
			var rs = (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
					(proxy, method, parameters) -> {
						if ("next".equals(method.getName())) return ++index[0] < rows.size();
						var row = rows.get(index[0]);
						return switch ((String) parameters[0]) {
							case "memory_summary" -> snapshot.summary;
							case "summary_through_message_id" -> snapshot.through;
							case "message_id" -> row == null ? null : row.getId();
							case "role" -> row.getRole();
							case "content" -> row.getContent();
							default -> throw new AssertionError(parameters[0]);
						};
					});
			try {
				return extractor.extractData(rs);
			} catch (SQLException error) {
				throw new IllegalStateException(error);
			}
		}

		@Override public synchronized int update(String sql, Object... args) {
			writes++;
			assertTrue(sql.contains("memory_summary = ?, summary_through_message_id = ?, updated_at = updated_at"));
			assertTrue(sql.contains("WHERE user_id = ? AND id = ? AND summary_through_message_id <=> ?"));
			var state = sessions.get(new Owner((Long) args[2], (Long) args[3]));
			if (state == null || !Objects.equals(state.through, args[4])) {
				rejectedWrites++;
				return 0;
			}
			state.summary = (String) args[0];
			state.through = (Long) args[1];
			return 1;
		}

		private static final class State {
			final List<AiMessage> messages = new ArrayList<>();
			volatile String summary;
			volatile Long through;
		}
	}
}
