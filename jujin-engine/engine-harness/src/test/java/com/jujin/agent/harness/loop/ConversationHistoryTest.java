package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.core.AgentMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨轮记忆：**模型要能看到之前的对话**。
 *
 * <p>缺陷（2026-11-09 对照 solon-ai 的 workingMemory 设计后发现）：`AgentLoop.run()` 每轮
 * 新建 transcript，只放这一条用户消息 —— 事件流里存着历史，但**从不回灌给模型**。
 * 用户问"那它呢"，模型看不到上一轮问了什么。
 *
 * <p>范围刻意收窄：**只回灌 message 事件**（用户/助手正文），不回放工具调用与结果。
 * 工具细节是上一轮的执行过程，回放既费上下文，又容易被模型当成这一轮的观察。
 */
class ConversationHistoryTest {

    private static final String ACC = AccountContext.LOCAL_ID;

    private static TurnRunner runner(SessionStore store, boolean enabled, int maxChars) {
        return new TurnRunner(store, new SessionHub(store), enabled, maxChars, null, 0, 0,
            new InMemoryTurnLeaseStore());
    }

    /** 跑一轮，返回本轮开始时 ctx 看到的历史快照。 */
    private static List<AgentMessage> runTurn(TurnRunner turns, String sessionId, String message) {
        var seen = new ArrayList<AgentMessage>();
        turns.run(ACC, sessionId, ctx -> {
            seen.addAll(ctx.history());
            return "ok";
        }, null);
        return seen;
    }

    @Test
    void historyCarriesPreviousMessages(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var turns = runner(store, true, 24_000);
        var rec = new SessionRecorder(store, ACC, "s1", null);

        rec.message("user", "茅台最近怎么样");
        rec.message("assistant", "营收稳、估值中位");
        rec.message("user", "那它呢");          // 本轮输入（TurnFactory 会先写）

        var history = runTurn(turns, "s1", "那它呢");

        assertEquals(3, history.size(), history.toString());
        assertEquals(AgentMessage.Role.USER, history.get(0).role());
        assertEquals("茅台最近怎么样", history.get(0).text());
        assertEquals(AgentMessage.Role.ASSISTANT, history.get(1).role());
        assertEquals(AgentMessage.Role.USER, history.get(2).role());
    }

    /** 上一轮的 [E#] 不能作为本轮证据带进模型历史；来源由消息事件保留。 */
    @Test
    void oldCitationMarkersAreStrippedFromModelHistory(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s-mark", null);
        rec.message("user", "查一下");
        rec.message("assistant", "结论 [E1] 来自公告 [E2]");

        var history = runTurn(runner(store, true, 24_000), "s-mark", "继续");

        assertEquals("结论 来自公告", history.get(1).text());
        assertEquals("结论 [E1] 来自公告 [E2]", store.messages(ACC, "s-mark").get(1).text(),
            "持久化的原文/引用标记不能被模型视图的裁剪改掉");
    }

    /** rewind 后模型上下文只能看到目标轮及之后的新消息，被截断的对话不能再回灌。 */
    @Test
    void rewindHidesTruncatedTurnsFromModelHistory(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s-rewind", null);
        rec.message("user", "保留的问题");
        rec.message("assistant", "保留的回答");
        long cut = store.events(ACC, "s-rewind").stream()
            .filter(e -> "message".equals(e.type()))
            .filter(e -> "assistant".equals(String.valueOf(e.data().get("role"))))
            .findFirst().orElseThrow().seq();
        rec.message("user", "被截断的问题");
        rec.message("assistant", "被截断的回答");
        rec.progress(com.jujin.agent.runtime.event.SessionEventType.MESSAGE_REWIND.type(),
            java.util.Map.of("cutSeq", cut, "throughTurnId", "t_old", "hiddenTurns", 1));
        rec.message("user", "新的问题");
        rec.message("assistant", "新的回答");

        var history = runTurn(runner(store, true, 24_000), "s-rewind", "下一问");

        var text = String.join("|", history.stream().map(AgentMessage::text).toList());
        assertTrue(text.contains("保留的问题"), text);
        assertTrue(text.contains("新的问题"), text);
        assertFalse(text.contains("被截断"), "被 rewind 隐藏的消息不能进入模型历史: " + text);
    }

    /** refusal 消息保留给用户，但不能连同提问一起进入下一轮上下文。 */
    @Test
    void refusalRoundIsDroppedFromContext(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s-refusal", null);
        rec.message("user", "问敏感问题");
        rec.message("assistant", "我不能协助这个请求", List.of(), "REFUSAL", "REFUSAL", false);
        rec.message("user", "换一个问题");
        rec.message("assistant", "正常回答");

        var history = runTurn(runner(store, true, 24_000), "s-refusal", "下一问");

        assertEquals(2, history.size(), history.toString());
        assertEquals("换一个问题", history.get(0).text());
        assertEquals("正常回答", history.get(1).text());
    }

    /** 模板回复即使被持久化，也不能作为下一轮上下文。 */
    @Test
    void templateRoundIsDroppedFromContext(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s-template", null);
        rec.message("user", "触发模板");
        rec.message("assistant", "这是一条模板回复", List.of(),
            "MODEL_DONE", "TEMPLATE", true);
        rec.message("user", "正常问题");
        rec.message("assistant", "正常回答");

        var history = runTurn(runner(store, true, 24_000), "s-template", "下一问");

        assertEquals(2, history.size(), history.toString());
        assertEquals("正常问题", history.get(0).text());
        assertEquals("正常回答", history.get(1).text());
    }

    /** 失败轮没有 assistant 正文时，assistant_status 要把待配对的 user 一起丢掉。 */
    @Test
    void failedTurnStatusDropsItsUnansweredUser(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s-failed", null);
        rec.message("user", "第一次失败的问题");
        rec.assistantStatus(false, null, "ERROR");
        rec.message("user", "第二次成功的问题");
        rec.message("assistant", "成功回答");

        var history = runTurn(runner(store, true, 24_000), "s-failed", "下一问");

        assertEquals(2, history.size(), history.toString());
        assertEquals("第二次成功的问题", history.get(0).text());
        assertEquals("成功回答", history.get(1).text());
    }

    /** 同一轮连续补充的 user 在失败状态下也要一起清掉，不能配到下一轮回答。 */
    @Test
    void failedStatusDropsAllPendingSteerUsers(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s-failed-steer", null);
        rec.message("user", "问题一");
        rec.message("user", "补充一");
        rec.assistantStatus(false, null, "ERROR");
        rec.message("user", "问题二");
        rec.message("assistant", "回答二");

        var history = runTurn(runner(store, true, 24_000), "s-failed-steer", "下一问");

        assertEquals(2, history.size(), history.toString());
        assertEquals("问题二", history.get(0).text());
        assertEquals("回答二", history.get(1).text());
    }

    /** 关掉开关 = 回到旧行为（每轮全新对话），便于对比与回滚。 */
    @Test
    void disabledSwitchYieldsNoHistory(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s2", null);
        rec.message("user", "早先的问题");
        rec.message("assistant", "早先的回答");

        assertTrue(runTurn(runner(store, false, 24_000), "s2", "新问题").isEmpty());
    }

    /** 超预算时从**旧到新**丢，且至少留最后一条。 */
    @Test
    void budgetDropsOldestFirstButKeepsTheLast(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s3", null);
        for (int i = 1; i <= 5; i++) {
            rec.message("user", "Q" + i + ":" + "x".repeat(100));
            rec.message("assistant", "A" + i + ":" + "y".repeat(100));
        }

        // 预算只够最后两条
        var history = runTurn(runner(store, true, 250), "s3", "下一问");

        assertTrue(history.size() >= 1);
        assertTrue(history.size() <= 2, "预算 250 只够两条 100 字符的消息: " + history.size());
        assertEquals("A5:" + "y".repeat(100), history.get(history.size() - 1).text(),
            "保留的必须是最新那条");
    }

    /** 进度/状态事件不能混进历史（它们不是对话）。 */
    @Test
    void nonMessageEventsAreNotHistory(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s4", null);
        rec.message("user", "问题");
        rec.progress("diagnosis_node", java.util.Map.of("label", "技术面"));
        rec.message("assistant", "回答");

        var history = runTurn(runner(store, true, 24_000), "s4", "下一个");

        assertEquals(2, history.size(), "只该有两条 message: " + history);
    }

    /** 本轮 user 消息若已被提前写入，去重后不能发两遍。 */
    @Test
    void currentInputIsNotDuplicated() {
        var ctx = new FakeCtx(List.of(
            AgentMessage.user("早先"),
            AgentMessage.assistant("早先的回答"),
            AgentMessage.user("本轮问题")));

        var history = TurnExecution.historyFor(ctx, "本轮问题");

        assertEquals(2, history.size(), history.toString());
        assertEquals("早先", history.get(0).text());
    }

    /** 定时任务路径不预写 user 消息：历史末条是上一轮的，不能被误删。 */
    @Test
    void trailingPreviousMessageIsNotDroppedWhenItDiffers() {
        var ctx = new FakeCtx(List.of(
            AgentMessage.user("上一轮问题"),
            AgentMessage.assistant("上一轮回答")));

        var history = TurnExecution.historyFor(ctx, "定时任务的提示词");

        assertEquals(2, history.size(), history.toString());
    }

    /** 只有 user 没有回答、或只有 assistant 没有提问的轮次，不能进模型上下文。 */
    @Test
    void usableRoundsDropOrphansButKeepSteerUsers() {
        var history = List.of(
            AgentMessage.user("Q1"), AgentMessage.assistant("A1"),
            AgentMessage.assistant("孤立回答"),
            AgentMessage.user("补充1"), AgentMessage.user("Q2"),
            AgentMessage.assistant("A2"),
            AgentMessage.user("没人回答的 Q3"));

        var usable = TurnExecution.usableRounds(history);

        assertEquals(List.of("Q1", "A1", "补充1", "Q2", "A2"),
            usable.stream().map(AgentMessage::text).toList());
    }

    /** 摘要前缀没有配对 user，但必须保留。 */
    @Test
    void usableRoundsKeepLeadingDigest() {
        var history = List.of(
            AgentMessage.assistant("[历史摘要] 用户偏好中线"),
            AgentMessage.user("Q1"), AgentMessage.assistant("A1"));

        var usable = TurnExecution.usableRounds(history);

        assertEquals(3, usable.size());
        assertTrue(usable.get(0).text().startsWith("[历史摘要]"));
    }

    // ── 端到端：模型真的收到了历史 ──────────────────────────

    /** 一个能产出工具的能力（TurnExecution 在空能力池时会直接拒绝执行）。 */
    private static com.jujin.agent.runtime.tool.Ability demoAbility() {
        var t = new com.jujin.agent.runtime.tool.Tool() {
            @Override public String name() { return "demo"; }
            @Override public String description() { return "demo"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public List<String> requiredParams() { return List.of(); }
            @Override public java.util.Map<String, Object> parametersSchema() {
                return java.util.Map.of("type", "object", "properties", java.util.Map.of());
            }
            @Override public com.jujin.agent.runtime.tool.ToolResult invoke(java.util.Map<String, Object> args) { return com.jujin.agent.runtime.tool.ToolResult.ok("ok"); }
        };
        return new com.jujin.agent.runtime.tool.Ability() {
            @Override public String id() { return "demo"; }
            @Override public String name() { return "demo"; }
            @Override public String description() { return "demo"; }
            @Override public List<com.jujin.agent.runtime.tool.Tool> toolsFor(
                    com.jujin.agent.runtime.tool.AbilityContext ctx) { return List.of(t); }
        };
    }

    /** 端到端：历史真的进到了发给模型的 transcript 里。 */
    @Test
    void modelReceivesHistoryThroughTurnExecution(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var rec = new SessionRecorder(store, ACC, "s9", null);
        rec.message("user", "茅台最近怎么样");
        rec.message("assistant", "营收稳");

        var seenByModel = new ArrayList<AgentMessage>();
        com.jujin.agent.runtime.core.AgentModel model = (history, tools) -> {
            seenByModel.addAll(history);
            return com.jujin.agent.runtime.core.AgentReply.finalText("答");
        };
        var turn = new TurnExecution(new com.jujin.agent.harness.ability.AbilityCatalog(
            List.of(demoAbility())), model);

        runner(store, true, 24_000).run(ACC, "s9",
            turn.body(com.jujin.agent.storage.AccountContext.local(),
                com.jujin.agent.storage.Market.CN, "那它呢"), null);

        var texts = seenByModel.stream().map(AgentMessage::text).toList();
        assertEquals(List.of("茅台最近怎么样", "营收稳", "那它呢"), texts,
            "模型应按时间顺序收到历史 + 本轮输入");
    }

    private record FakeCtx(List<AgentMessage> history) implements TurnRunner.Context {
        @Override public String accountId() { return "local"; }
        @Override public String sessionId() { return "s"; }
        @Override public boolean cancelled() { return false; }
        @Override public void log(String message) { }
        @Override public com.jujin.agent.runtime.tool.AbilityContext.EventSink events() {
            return com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP;
        }
    }
}
