package com.jujin.agent.effects;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.StopReason;

/**
 * 副作用声明 + 审批闸。
 *
 * <p>核心要求：**被问/被拒的工具绝不能产生副作用**。所以测试要验证的不只是"返回了什么"，
 * 而是"那个工具到底有没有被执行过"。
 */
class ApprovalTest {

    /** 计数用的工具：记录被真正执行的次数。 */
    private static final class Counting implements Tool {
        final List<String> calls = new ArrayList<>();
        private final String name;
        private final Sensitivity sensitivity;

        Counting(String name, Sensitivity sensitivity) {
            this.name = name;
            this.sensitivity = sensitivity;
        }

        @Override public String name() { return name; }
        @Override public String description() { return name; }
        @Override public Map<String, Object> parametersSchema() {
            return Map.of("type", "object", "properties", Map.of());
        }
        @Override public Sensitivity sensitivity() { return sensitivity; }
        @Override public ToolResult invoke(Map<String, Object> args) {
            calls.add(name);
            return ToolResult.ok(name + " 执行了");
        }
    }

    private static AgentModel oneCallThenDone(String toolName) {
        return new AgentModel() {
            private int turn = 0;
            @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
                return turn++ == 0
                    ? AgentReply.calls(AgentReply.call("c1", toolName, Map.of()))
                    : AgentReply.finalText("完成");
            }
        };
    }

    // ── 声明 ────────────────────────────────────────────────

    @Test
    void defaultsAreConservative() {
        var a = new Tool() {
            @Override public String name() { return "x"; }
            @Override public String description() { return "x"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of("type", "object"); }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return ""; }
        };
        // 2026-11-09 起默认 WRITE（fail-closed）：忘声明 = 多问一句，而不是悄悄放行
        // 见 ToolDefaultsTest —— 这里只钉"默认值不是 READ"
        assertEquals(Sensitivity.WRITE, a.sensitivity(), "忘记声明时默认按写操作处理");
        assertEquals(CostTier.FREE, a.costTier(), "忘记声明时默认不花钱");
        assertNull(a.whenToUse(), "缺少用法说明是可接受的（不阻塞）");
    }

    @Test
    void specCarriesWhenToUseAndSensitivity() {
        var a = new Counting("save", Sensitivity.WRITE);
        var spec = new Counting("q", Sensitivity.READ).spec();
        assertEquals(Sensitivity.READ, spec.sensitivity());
        assertFalse(spec.mayNeedApproval());
        assertEquals(Sensitivity.WRITE, a.spec().sensitivity());
        assertTrue(a.spec().mayNeedApproval());
    }

    /** whenToUse 必须拼进给模型的说明里 —— 否则线上就没有这个信息。 */
    @Test
    void modelDescriptionMergesWhenToUse() {
        var with = new ToolSpec("t", "查行情", "需要现价时", Sensitivity.READ, Map.of());
        assertTrue(with.modelDescription().contains("查行情"));
        assertTrue(with.modelDescription().contains("需要现价时"));

        var without = new ToolSpec("t", "查行情", null, Sensitivity.READ, Map.of());
        assertEquals("查行情", without.modelDescription(), "没写 whenToUse 就不加多余文本");
    }

    // ── 策略判定顺序：DENY > ALLOW > ASK ────────────────────

    @Test
    void permissiveAllowsEverything() {
        var p = ApprovalPolicy.permissive();
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, p.decide(new Counting("a", Sensitivity.READ).spec()));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, p.decide(new Counting("b", Sensitivity.WRITE).spec()));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, p.decide(new Counting("c", Sensitivity.NETWORK).spec()));
    }

    @Test
    void confirmWritesAsksOnlyForSideEffects() {
        var p = ApprovalPolicy.confirmWrites();
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, p.decide(new Counting("q", Sensitivity.READ).spec()));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK, p.decide(new Counting("w", Sensitivity.WRITE).spec()));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK, p.decide(new Counting("n", Sensitivity.NETWORK).spec()),
            "外发请求也要问 —— 发出去收不回");
    }

    @Test
    void readOnlyDeniesSideEffects() {
        var p = ApprovalPolicy.readOnly();
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, p.decide(new Counting("q", Sensitivity.READ).spec()));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.DENY, p.decide(new Counting("w", Sensitivity.WRITE).spec()));
    }

    // ── 无人值守（定时任务）────────────────────────────────

    /** 读与外发放行、写入默认拒绝、白名单例外。 */
    @Test
    void unattendedAllowsReadAndNetworkDeniesWrite() {
        var p = ApprovalPolicy.unattended(java.util.Set.of("save_report"));

        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW,
            p.decide(new Counting("get_quote", Sensitivity.READ).spec()));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW,
            p.decide(new Counting("web_search", Sensitivity.NETWORK).spec()),
            "定时跑「每天的新闻面」必须能联网");
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.DENY,
            p.decide(new Counting("add_to_watchlist", Sensitivity.WRITE).spec()));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.DENY,
            p.decide(new Counting("schedule_create", Sensitivity.WRITE).spec()),
            "不得在无人监督时给自己加定时任务（自我放大回路）");
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW,
            p.decide(new Counting("save_report", Sensitivity.WRITE).spec()),
            "定时任务的产物要落库，这是白名单存在的理由");
    }

    /**
     * 无人值守**绝不产生 ASK**。
     *
     * <p>这是这条策略与 {@code confirmWrites()} 的根本区别：没人能回答 ASK，
     * 而一次 ASK 会把这一轮挂成 AWAITING_USER 并永远等下去。
     */
    @Test
    void unattendedNeverAsks() {
        var p = ApprovalPolicy.unattended(java.util.Set.of());

        for (var spec : List.of(
                new Counting("r", Sensitivity.READ).spec(),
                new Counting("w", Sensitivity.WRITE).spec(),
                new Counting("n", Sensitivity.NETWORK).spec())) {
            assertNotEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK, p.decide(spec),
                "无人值守不能出现 ASK：" + spec.name());
        }
    }

    @Test
    void perToolConfirmOverridesLevel() {
        var p = ApprovalPolicy.permissive().requireConfirmFor("get_quote");
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK, p.decide(new Counting("get_quote", Sensitivity.READ).spec()),
            "按名字收紧，即使它是只读的");
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, p.decide(new Counting("other", Sensitivity.READ).spec()));
    }

    @Test
    void nullSpecIsDenied() {
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.DENY, ApprovalPolicy.permissive().decide((ToolSpec) null));
    }

    // ── 闸门行为：不执行 ────────────────────────────────────

    /** ASK：工具**不得被执行**，且回灌文本必须说清"未执行"。 */
    @Test
    void askPreventsExecutionAndSaysSo() {
        var write = new Counting("save_it", Sensitivity.WRITE);
        var tools = new ToolRegistry().register(write);
        var loop = new AgentLoop(ApprovalPolicy.confirmWrites());

        var outcome = loop.run(oneCallThenDone("save_it"), tools, "存档");

        assertTrue(write.calls.isEmpty(), "**被问的工具绝不能产生副作用**");
        assertTrue(outcome.transcript().stream()
                .anyMatch(m -> m.text() != null && m.text().contains("本次未执行")),
            "必须说清未执行，否则模型会以为已经做了");
        assertEquals(1, outcome.toolFailures(), "ASK 计为一次失败（未完成）");
    }

    @Test
    void denyPreventsExecutionAndSaysWhy() {
        var write = new Counting("save_it", Sensitivity.WRITE);
        var tools = new ToolRegistry().register(write);
        var loop = new AgentLoop(ApprovalPolicy.readOnly());

        var outcome = loop.run(oneCallThenDone("save_it"), tools, "存档");

        assertTrue(write.calls.isEmpty());
        assertTrue(outcome.transcript().stream()
                .anyMatch(m -> m.text() != null && m.text().contains("不被允许")));
    }

    /** ALLOW 路径必须照常执行（闸门不能把正常路径也挡住）。 */
    @Test
    void allowExecutesNormally() {
        var read = new Counting("get_quote", Sensitivity.READ);
        var tools = new ToolRegistry().register(read);
        var loop = new AgentLoop(ApprovalPolicy.readOnly());

        var outcome = loop.run(oneCallThenDone("get_quote"), tools, "查价");

        assertEquals(List.of("get_quote"), read.calls);
        assertEquals(StopReason.MODEL_DONE, outcome.stop());
        assertEquals(0, outcome.toolFailures());
    }
}
