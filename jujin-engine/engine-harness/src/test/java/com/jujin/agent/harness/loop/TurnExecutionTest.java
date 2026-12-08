package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * agent 路径 —— **工具的唯一来源是能力池**。
 *
 * <p>验收点不是"能跑"，而是三件事：工具真的来自能力池 · 空池/无模型要明说 ·
 * 审批被拦时这一轮应为"在等答复"而非"完成"。
 */
class TurnExecutionTest {

    private static Ability ability(String id, Tool... tools) {
        return new Ability() {
            @Override public String id() { return id; }
            @Override public String name() { return id; }
            @Override public String description() { return id; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(tools); }
        };
    }

    private static Tool tool(String name, Sensitivity sens, AtomicInteger calls) {
        return new Tool() {
            @Override public String name() { return name; }
            @Override public String description() { return name; }
            @Override public Sensitivity sensitivity() { return sens; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                calls.incrementAndGet();
                return name + " 结果";
            }
        };
    }

    private static AgentModel scripted(com.jujin.agent.runtime.core.AgentReply... turns) {
        var q = new java.util.ArrayDeque<>(List.of(turns));
        return new AgentModel() {
            @Override public com.jujin.agent.runtime.core.AgentReply next(
                    List<AgentMessage> h, List<ToolSpec> t) {
                return q.isEmpty()
                    ? com.jujin.agent.runtime.core.AgentReply.finalText("（剧本用尽）")
                    : q.poll();
            }
        };
    }

    private static TurnRunner.Context ctx() {
        return new TurnRunner.Context() {
            @Override public String accountId() { return "local"; }
            @Override public String sessionId() { return "s1"; }
            @Override public boolean cancelled() { return false; }
            @Override public void log(String message) { }
            @Override public com.jujin.agent.runtime.tool.AbilityContext.EventSink events() {
                return com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP;
            }
            @Override public java.util.List<com.jujin.agent.runtime.core.AgentMessage> history() {
                return java.util.List.of();
            }
        };
    }

    @Test
    void toolsComeFromCatalog() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("market", tool("get_quote", Sensitivity.READ, calls)),
            ability("web", tool("web_fetch", Sensitivity.NETWORK, calls))));

        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("查完了"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查一下").run(ctx());

        assertEquals("查完了", r.text());
        assertEquals(1, calls.get(), "工具应被真的调用");
        assertEquals("MODEL_DONE", r.stop());
    }

    @Test
    void emptyCatalogSaysSo() throws Exception {
        var r = new TurnExecution(new AbilityCatalog(List.of()), scripted(), ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查").run(ctx());
        assertTrue(r.text().contains("没有可用能力"), r.text());
        assertEquals("NO_TOOLS", r.stop());
    }

    @Test
    void missingModelSaysSo() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(ability("m", tool("t", Sensitivity.READ, calls))));
        var r = new TurnExecution(cat, null, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查").run(ctx());
        assertTrue(r.text().contains("未配置 LLM"), r.text());
        assertEquals("NO_MODEL", r.stop());
        assertEquals(0, calls.get());
    }

    /** 审批被拦 → 本轮是"在等答复"，且**工具不得执行**。 */
    @Test
    void approvalBlockMarksAwaiting() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("report", tool("save_report", Sensitivity.WRITE, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("要存档吗？"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.confirmWrites())
            .body(AccountContext.local(), Market.CN, "存一下").run(ctx());

        assertTrue(r.awaitingApproval(), "WRITE 被拦 ⇒ 在等用户答复");
        assertTrue(TurnExecution.isAwaiting(r));
        assertEquals(0, calls.get(), "被拦的工具不得执行");
    }

    // ── 无人值守（定时任务派生实例）────────────────────────

    /**
     * {@code withApprovals} 派生的实例按新策略执行：白名单内的写工具放行，
     * 其它写入被拒，且**不挂起**。
     *
     * <p>这正是定时任务原来缺的一环：它复用了交互式对话那个 permissive 单例，
     * 于是无人监督时也能改自选、改画像、甚至再建一条定时任务。
     */
    @Test
    void withApprovalsDeniesWritesExceptAllowlist() throws Exception {
        var reportCalls = new AtomicInteger();
        var scheduleCalls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("report", tool("save_report", Sensitivity.WRITE, reportCalls)),
            ability("automation", tool("schedule_create", Sensitivity.WRITE, scheduleCalls))));

        var permissive = new TurnExecution(cat, scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c2", "schedule_create", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("完")),
            ApprovalPolicy.permissive());

        var r = permissive
            .withApprovals(ApprovalPolicy.unattended(java.util.Set.of("save_report")))
            .body(AccountContext.local(), Market.CN, "跑一轮定时任务").run(ctx());

        assertEquals(1, reportCalls.get(), "白名单内的写工具要执行（定时任务的产物要落库）");
        assertEquals(0, scheduleCalls.get(), "无人值守时不得自建定时任务");
        assertFalse(r.awaitingApproval(),
            "DENY 不能变成 ASK —— 定时任务没人答复，ASK 会把这一轮永远挂住");
    }

    /** 派生实例不改原实例：交互式对话仍按 permissive 跑。 */
    @Test
    void withApprovalsDoesNotMutateSource() throws Exception {
        var derivedCalls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("automation", tool("schedule_create", Sensitivity.WRITE, derivedCalls))));

        new TurnExecution(cat, scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "schedule_create", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("好")), ApprovalPolicy.permissive())
            .withApprovals(ApprovalPolicy.unattended(java.util.Set.of()))
            .body(AccountContext.local(), Market.CN, "建个定时").run(ctx());

        assertEquals(0, derivedCalls.get(), "派生实例应拒绝写入");
    }

    @Test
    void readToolDoesNotAwait() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("market", tool("get_quote", Sensitivity.READ, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("答"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.confirmWrites())
            .body(AccountContext.local(), Market.CN, "查").run(ctx());

        assertFalse(r.awaitingApproval());
        assertEquals(1, calls.get());
    }

    @Test
    void runsThroughTurnRunnerAndEndsIdle(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var runner = new TurnRunner(store, new SessionHub(store));
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("market", tool("get_quote", Sensitivity.READ, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("答"));

        var result = runner.run("local", "s1",
            new TurnExecution(cat, model, ApprovalPolicy.permissive())
                .body(AccountContext.local(), Market.CN, "查"),
            TurnExecution::awaitingTools);

        assertTrue(result.ok(), result.error());
        assertEquals(SessionStore.TurnState.IDLE, store.turnState("local", "s1"));
        assertEquals(1, calls.get());
    }

    /** 被拦时 TurnRunner 应把会话置为 AWAITING_USER —— 否则下一轮答复接不上。 */
    @Test
    void approvalBlockLeavesSessionAwaiting(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var runner = new TurnRunner(store, new SessionHub(store));
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("report", tool("save_report", Sensitivity.WRITE, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "save_report", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("要存档吗？"));

        runner.run("local", "s1",
            new TurnExecution(cat, model, ApprovalPolicy.confirmWrites())
                .body(AccountContext.local(), Market.CN, "存"),
            TurnExecution::awaitingTools);

        assertEquals(SessionStore.TurnState.AWAITING_USER, store.turnState("local", "s1"),
            "审批等待必须落成会话状态");
    }

    // ── 本轮系统提示（日期/画像/记忆）─────────────────────────

    /**
     * 每轮的系统提示必须**真的到模型手里**，且静态正文在前。
     *
     * <p>防的是"拼好了但没用"：TurnExecution 是单例，模型也是构造期注入的；
     * 没有 {@code withSystemPrompt} 这一跳，日期与画像永远到不了线上。
     */
    @Test
    void dynamicPromptReachesModel(@TempDir Path dir) throws Exception {
        var seenPrompt = new java.util.concurrent.atomic.AtomicReference<String>();
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(ability("m", tool("t", Sensitivity.READ, calls))));

        AgentModel model = new AgentModel() {
            @Override public AgentModel withSystemPrompt(String p) {
                seenPrompt.set(p);
                return this;
            }
            @Override public com.jujin.agent.runtime.core.AgentReply next(
                    List<AgentMessage> h, List<ToolSpec> t) {
                return com.jujin.agent.runtime.core.AgentReply.finalText("好");
            }
        };

        var source = new com.jujin.agent.harness.prompt.ChatContextSource() {
            @Override public com.jujin.agent.harness.prompt.ChatContext forTurn(
                    String accountId, String sessionId) {
                return new com.jujin.agent.harness.prompt.ChatContext(
                    java.time.LocalDate.of(2026, 11, 11), "本地账户", "风险承受 保守型",
                    "- [偏好] 不碰 ST\n");
            }
        };

        TurnExecution.builder(cat, model)
            .approvals(ApprovalPolicy.permissive())
            .contextChars(120_000, 16_384)
            .contextSource(source)
            .build()
            .body(AccountContext.local(), Market.CN, "伯克希尔怎么样").run(ctx());

        String prompt = seenPrompt.get();
        assertNotNull(prompt, "模型没收到系统提示");
        assertTrue(prompt.startsWith(com.jujin.agent.harness.prompt.ChatPrompt.CORE),
            "动态内容跑到了静态正文前面（提示词缓存会全灭）");
        assertTrue(prompt.contains("2026-11-11"));
        assertTrue(prompt.contains("保守型"));
        assertTrue(prompt.contains("不碰 ST"));
    }

    /** 上下文来源抛异常不能拖垮这一轮 —— 退化成"只有日期"。 */
    @Test
    void contextSourceFailureDoesNotBreakTheTurn() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(ability("m", tool("t", Sensitivity.READ, calls))));
        var model = scripted(com.jujin.agent.runtime.core.AgentReply.finalText("好"));

        var r = TurnExecution.builder(cat, model)
            .approvals(ApprovalPolicy.permissive())
            .contextChars(120_000, 16_384)
            .contextSource((a, s) -> { throw new IllegalStateException("画像库坏了"); })
            .build()
            .body(AccountContext.local(), Market.CN, "在吗").run(ctx());

        assertEquals("好", r.text());
        assertEquals("MODEL_DONE", r.stop());
    }

    // ── 数字接地 ────────────────────────────────────────────

    /** 工具给了 1444.99，回答里却写 1588.00 —— 必须被点出来。 */
    @Test
    void ungroundedNumberIsCalledOut() throws Exception {
        var cat = new AbilityCatalog(List.of(ability("market", new Tool() {
            @Override public String name() { return "get_quote"; }
            @Override public String description() { return "行情"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                return "600519 最新价 1444.99 元";
            }
        })));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("600519 最新价 1588.00 元。"));

        var events = new java.util.ArrayList<String>();
        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "茅台多少",
                (type, data) -> events.add(type))
            .run(ctx());

        assertTrue(r.text().contains("1588.00"), "原回答要保留");
        assertTrue(r.text().contains("⚠️"), "缺出处要加脚注，实际：" + r.text());
        assertTrue(events.contains("grounding_warn"), "事件流要能看到，实际：" + events);
    }

    /** 没有工具调用却报出记忆 id —— 动作接地要在回答末尾点出来。 */
    @Test
    void fabricatedMemoryIdIsCalledOut() throws Exception {
        var cat = new AbilityCatalog(List.of(
            ability("m", tool("t", Sensitivity.READ, new AtomicInteger()))));
        var model = scripted(com.jujin.agent.runtime.core.AgentReply.finalText(
            "已写入，id：`m-05950cb7`"));

        var events = new java.util.ArrayList<String>();
        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "记住这条",
                (type, data) -> events.add(type))
            .run(ctx());

        assertTrue(r.text().contains("⚠️"), "缺动作脚注，实际：" + r.text());
        assertTrue(events.contains("action_warn"), "事件流要能看到，实际：" + events);
    }

    /** 有出处的数字不该被加脚注（误报一次，用户就不再信这个提示）。 */
    @Test
    void groundedAnswerStaysClean() throws Exception {
        var cat = new AbilityCatalog(List.of(ability("market", new Tool() {
            @Override public String name() { return "get_quote"; }
            @Override public String description() { return "行情"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                return "600519 最新价 1444.99 元，涨 0.55%";
            }
        })));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "get_quote", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("最新价 1444.99 元，涨 0.55%。"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "茅台多少").run(ctx());

        assertFalse(r.text().contains("⚠️"), "有出处却报了：" + r.text());
    }

    /** 没调工具（纯对话）不校验 —— 否则会把"复利算出来的 2.16"当成造假。 */
    @Test
    void chatWithoutToolsIsNotFlagged() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(ability("m", tool("t", Sensitivity.READ, calls))));
        var model = scripted(com.jujin.agent.runtime.core.AgentReply.finalText(
            "10 年 8% 年化大约 2.16 倍。"));

        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "讲讲复利").run(ctx());

        assertFalse(r.text().contains("⚠️"), r.text());
    }

    // ── 记忆沉淀 ────────────────────────────────────────────

    /** 一轮结束后，hook 要收到**本轮完整 transcript**（含工具结果）。 */
    @Test
    void memoryHookReceivesTranscript() throws Exception {
        var calls = new AtomicInteger();
        var cat = new AbilityCatalog(List.of(
            ability("m", tool("t", Sensitivity.READ, calls))));
        var model = scripted(
            com.jujin.agent.runtime.core.AgentReply.calls(
                com.jujin.agent.runtime.core.AgentReply.call("c1", "t", Map.of())),
            com.jujin.agent.runtime.core.AgentReply.finalText("好"));

        var latch = new java.util.concurrent.CountDownLatch(1);
        var got = new java.util.concurrent.atomic.AtomicReference<List<AgentMessage>>();

        TurnExecution.builder(cat, model)
            .approvals(ApprovalPolicy.permissive())
            .contextChars(120_000, 16_384)
            .memoryHook((accountId, sessionId, transcript) -> {
                got.set(transcript);
                latch.countDown();
            })
            .build()
            .body(AccountContext.local(), Market.CN, "记住我只做中线").run(ctx());

        assertTrue(latch.await(3, java.util.concurrent.TimeUnit.SECONDS), "沉淀口没被调用");
        var transcript = got.get();
        assertTrue(transcript.stream().anyMatch(m -> m.role() == AgentMessage.Role.USER
            && m.text().contains("我只做中线")), "缺用户原话");
        assertTrue(transcript.stream().anyMatch(m -> m.role() == AgentMessage.Role.TOOL),
            "缺工具结果 —— 提炼「最后定了什么」需要看到它");
    }

    /**
     * 沉淀口只能看到**本轮**。
     *
     * <p>transcript 是从会话历史接上去的；整段交给抽取器，会让每轮都把前几轮说过的
     * 偏好重新抽一遍（措辞不同，store 的字面去重挡不住），记忆条数随轮数单调上涨。
     */
    @Test
    void memoryHookSeesOnlyCurrentTurn() throws Exception {
        var cat = new AbilityCatalog(List.of(
            ability("m", tool("t", Sensitivity.READ, new AtomicInteger()))));
        var model = scripted(com.jujin.agent.runtime.core.AgentReply.finalText("好"));

        var latch = new java.util.concurrent.CountDownLatch(1);
        var got = new java.util.concurrent.atomic.AtomicReference<List<AgentMessage>>();
        var withHistory = new TurnRunner.Context() {
            @Override public String accountId() { return "local"; }
            @Override public String sessionId() { return "s1"; }
            @Override public boolean cancelled() { return false; }
            @Override public void log(String message) { }
            @Override public com.jujin.agent.runtime.tool.AbilityContext.EventSink events() {
                return com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP;
            }
            @Override public java.util.List<AgentMessage> history() {
                return java.util.List.of(
                    AgentMessage.user("上一轮：我只做中线"),
                    AgentMessage.assistant("记下了"));
            }
        };

        TurnExecution.builder(cat, model)
            .approvals(ApprovalPolicy.permissive())
            .contextChars(120_000, 16_384)
            .memoryHook((accountId, sessionId, transcript) -> {
                got.set(transcript);
                latch.countDown();
            })
            .build()
            .body(AccountContext.local(), Market.CN, "这一轮换个话题").run(withHistory);

        assertTrue(latch.await(3, java.util.concurrent.TimeUnit.SECONDS), "沉淀口没被调用");
        var transcript = got.get();
        assertTrue(transcript.stream().noneMatch(m -> m.text() != null
                && m.text().contains("上一轮")), "历史混进了沉淀口：" + transcript);
        assertEquals(AgentMessage.Role.USER, transcript.get(0).role());
        assertEquals("这一轮换个话题", transcript.get(0).text());
    }
}
