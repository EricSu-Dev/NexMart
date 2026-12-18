package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.model.entity.ai.AiMessage;
import com.nex.nexmart.service.ai.rag.RagRetrievalService;
import com.nex.nexmart.service.ai.rag.RagSearchResult;
import com.nex.nexmart.service.ai.rag.RagChunk;
import com.nex.nexmart.service.ai.rag.RagHit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AiMixedQuestionsRegressionTest {
    @Test
    void orderCountAndRulesReachStreamingModelTogether() {
        var observed = new AtomicReference<String>();
        var search = new AtomicInteger();
        var context = new AiContextService(null, null, null, null, null, null, null, null, null) {
            @Override public String queryOrders(Long user, List<Integer> statuses, String mode) {
                assertEquals(7L, user); assertEquals(List.of(2, 3), statuses); assertEquals("count", mode);
                return "本人未收货订单共 8 笔";
            }
        };
        var rag = new RagRetrievalService(null, null) {
            @Override public RagSearchResult searchForAnswer(String query, int limit) {
                search.incrementAndGet(); return rule("退款规则资料");
            }
        };
        var knowledge = new AiKnowledgeService(null);
        var chat = chat("{\"intents\":[\"query_order\"],\"orderQueryScope\":\"all\",\"orderQueryMode\":\"count\",\"orderStatuses\":[2,3],\"knowledgeNeeded\":true}", context, rag, knowledge, observed);
        String answer = ask(chat, "我有多少订单没收到货，退款规则是什么？");
        assertTrue(answer.contains("本人未收货订单共 8 笔"));
        assertTrue(answer.contains("退款规则资料"));
        assertEquals(1, search.get());
        assertTrue(observed.get().contains("本人未收货订单共 8 笔"));
        assertTrue(observed.get().contains("退款规则资料"));
    }

    @Test
    void countAndEligibilityKeepCountAndRequireSelection() {
        var observed = new AtomicReference<String>();
        var context = new AiContextService(null, null, null, null, null, null, null, null, null) {
            @Override public String queryOrders(Long user, List<Integer> statuses, String mode) {
                assertEquals(7L, user); assertEquals(List.of(2, 3), statuses); return "本人未收货订单共 8 笔";
            }
        };
        var chat = chat("{\"intents\":[\"query_order\",\"query_refund_eligibility\"],\"orderQueryScope\":\"all\",\"orderQueryMode\":\"count\",\"orderStatuses\":[2,3],\"knowledgeNeeded\":false}", context, null, null, observed);
        String answer = ask(chat, "我有几笔订单没收到货，能申请退款吗？");
        assertTrue(answer.contains("本人未收货订单共 8 笔"));
        assertTrue(answer.contains("请先从我的订单选择"));
        assertTrue(observed.get().contains("本人未收货订单共 8 笔"));
        assertTrue(observed.get().contains("请先从我的订单选择"));
    }

    @Test
    void refundArrivalCountDoesNotQueryOrdersOrRefundRecords() {
        var observed = new AtomicReference<String>();
        var chat = chat("{\"intents\":[\"query_order\",\"query_refund\"],\"orderQueryScope\":\"all\",\"orderQueryMode\":\"count\",\"knowledgeNeeded\":false}", null, null, null, observed);
        String answer = String.join("", chat.chat(7L, 31L, "我有多少笔退款还没到账？", null, null, 99L)
                .collectList().block(Duration.ofSeconds(5)));
        assertTrue(answer.contains("暂时无法准确统计尚未到账的订单数量"));
        assertNull(observed.get());
    }

    @Test
    void genericRefundTimingUsesKnowledgeWithoutReadingAttachedRefund() {
        var observed = new AtomicReference<String>();
        var retrieved = new AtomicReference<String>();
        var knowledge = new AiKnowledgeService(null);
        var rag = new RagRetrievalService(null, null) {
            @Override public RagSearchResult searchForAnswer(String query, int limit) {
                retrieved.set(query);
                return RagSearchResult.fromHits(List.of());
            }
        };
        var chat = chat("{\"intents\":[\"query_refund\"],\"knowledgeNeeded\":false}", null, rag, knowledge, observed);
        String question = "退款一般多久能够到账？";
        String answer = String.join("", chat.chat(7L, 31L, question, null, null, 99L)
                .collectList().block(Duration.ofSeconds(5)));
        assertEquals(question, retrieved.get());
        assertTrue(answer.contains("无法核实实际到账日期"));
        assertNull(observed.get());
    }

    @Test
    void refundArrivalCountAndOtherOrderQuestionBothSurvive() {
        var observed = new AtomicReference<String>();
        var context = new AiContextService(null, null, null, null, null, null, null, null, null) {
            @Override public String queryOrders(Long user, List<Integer> statuses, String mode) {
                assertEquals(7L, user); assertEquals(List.of(3), statuses); return "本人待收货订单共 5 笔";
            }
        };
        var chat = chat("{\"intents\":[\"query_order\",\"query_refund\"],\"orderQueryScope\":\"all\",\"orderQueryMode\":\"count\",\"orderStatuses\":[3],\"knowledgeNeeded\":false}", context, null, null, observed);
        String answer = ask(chat, "我有多少订单还没收到退款，我有多少待收货订单？");
        assertTrue(answer.contains("暂时无法准确统计尚未到账的订单数量"));
        assertTrue(observed.get().contains("本人待收货订单共 5 笔"));
        assertTrue(observed.get().contains("暂时无法准确统计尚未到账的订单数量"));
    }

    @Test
    void attachedOrderEligibilityAndRulesReachModelTogether() throws Exception {
        var observed = new AtomicReference<String>();
        var checked = new AtomicInteger();
        var context = new AiContextService(null, null, null, null, null, null, null, null, null) {
            @Override com.nex.nexmart.model.entity.order.Order findCurrentOrder(Long user, Long id, boolean address) {
                assertEquals(7L, user); assertEquals(21L, id);
                var order = new com.nex.nexmart.model.entity.order.Order(); order.setId(id); return order;
            }
            @Override String describeCurrentOrder(com.nex.nexmart.model.entity.order.Order order) { return "当前本人订单"; }
        };
        var rag = new RagRetrievalService(null, null) {
            @Override public RagSearchResult searchForAnswer(String q, int n) { return rule("退货流程资料"); }
        };
        var knowledge = new AiKnowledgeService(null);
        var chat = chat("{\"intents\":[\"query_refund_eligibility\"],\"knowledgeNeeded\":true}", context, rag, knowledge, observed);
        var field = AiChatService.class.getDeclaredField("refundEligibilityService"); field.setAccessible(true);
        field.set(chat, new AiRefundEligibilityService(null, null, null, null) {
            @Override public String describe(Long user, Long order) {
                assertEquals(7L, user); assertEquals(21L, order); checked.incrementAndGet(); return "订单资格已核实";
            }
        });
        String answer = String.join("", chat.chat(7L, 31L, "这单还能退吗，退货流程是什么？", null, 21L, null).collectList().block(Duration.ofSeconds(5)));
        assertEquals(1, checked.get());
        assertTrue(observed.get().contains("订单资格已核实"));
        assertTrue(observed.get().contains("退货流程资料"));
        assertTrue(answer.contains("订单资格已核实"));
        assertTrue(answer.contains("退货流程资料"));
    }

    private static RagSearchResult rule(String content) {
        return RagSearchResult.fromHits(List.of(new RagHit(new RagChunk("rule", "商城规则", "test.md", 0, content), 1)));
    }

    private AiChatService chat(String json, AiContextService context, RagRetrievalService rag, AiKnowledgeService knowledge, AtomicReference<String> observed) {
        var classifier = new AiIntentClassifier(ChatClient.create(p -> response(json)), new ObjectMapper());
        ChatModel model = new ChatModel() {
            @Override public ChatResponse call(Prompt prompt) { return response("模拟回复"); }
            @Override public Flux<ChatResponse> stream(Prompt prompt) {
                String input = prompt.getUserMessage().getText();
                observed.set(input);
                String answer = (input.contains("本人未收货订单共 8 笔") ? "本人未收货订单共 8 笔。" : "")
                        + (input.contains("退款规则资料") ? "退款规则资料。" : "")
                        + (input.contains("请先从我的订单选择") ? "请先从我的订单选择。" : "")
                        + (input.contains("订单资格已核实") ? "订单资格已核实。" : "")
                        + (input.contains("退货流程资料") ? "退货流程资料。" : "");
                return Flux.just(response(answer.isEmpty() ? "模拟回复" : answer));
            }
        };
        var persistence = new AiChatPersistenceService(null, null, null) {
            @Override public List<AiMessage> loadRecent(Long u, Long s, int n) { return List.of(); }
            @Override public void saveTurn(Long u, Long s, String q, String answer) { }
        };
        return new AiChatService(ChatClient.create(model), knowledge, context, null, rag, classifier, persistence, new AiChatMemoryService(persistence, null, null, false), List.of());
    }
    private static ChatResponse response(String text) { return new ChatResponse(List.of(new Generation(new AssistantMessage(text)))); }
    private String ask(AiChatService chat, String q) { return String.join("", chat.chat(7L, 31L, q, null, null, null).collectList().block(Duration.ofSeconds(5))); }
}
