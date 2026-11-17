package com.jujin.agent.assess.agent;

import com.jujin.agent.assess.analyst.AnalystBase;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.manager.ResearchManager;
import com.jujin.agent.assess.agent.AgentDiagnosis;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * agent 模式的两块关键语义 —— **咨询**与**结果映射**。
 *
 * <p>为什么单独测这两处：循环本身（多轮、工具回灌、轮数上限）由 runtime 的
 * `AgentLoopTest` 覆盖；这里要钉的是这次切片新写的东西：
 * <ol>
 *   <li>{@code consult_analyst} 真的把某个维度跑起来、把结论回灌给模型，并记进账本；</li>
 *   <li>预算用尽时**不再调模型**，只回一句"收敛吧"（否则"预算"形同虚设）；</li>
 *   <li>PM 的最终 JSON 走与 DAG 的 PM 相同的护栏（仓位上限、看多零仓降级、数值兜底）。</li>
 * </ol>
 */
class AgentDiagnosisTest {

    /** 一个"能跑完"的假分析师：analyze 写结论，ask 回一句话。 */
    private static final class FakeAnalyst extends AnalystBase {
        final AtomicInteger analyzed = new AtomicInteger();
        final AtomicInteger asked = new AtomicInteger();

        FakeAnalyst() {
            super(new LlmClient() {
                @Override public JsonObject chatStructured(String s, String u) {
                    return JsonUtils.parseObject(
                        "{\"llm_sentiment\":\"bullish\",\"llm_confidence\":72,"
                            + "\"llm_summary\":\"估值有安全边际，等回踩\"}");
                }
                @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                    return JsonUtils.parseObject("{}");
                }
            }, null);
        }

        @Override public String role() { return "analyst_technical"; }
        @Override public String label() { return "技术面"; }

        @Override protected String buildContext(FlowContext ctx, String code, String name, Market m) {
            return "";
        }
        @Override protected JsonObject callLlm(String context, String name, Market market) {
            analyzed.incrementAndGet();
            return JsonUtils.parseObject(
                "{\"llm_sentiment\":\"bullish\",\"llm_confidence\":72,"
                    + "\"llm_summary\":\"估值有安全边际，等回踩\"}");
        }
        @Override protected String failMessage() { return "不可用"; }
        @Override public String ask(FlowContext ctx, String question) {
            asked.incrementAndGet();
            return "技术面答：" + question;
        }
    }

    private AgentDiagnosis agent(FakeAnalyst a) {
        // 只测咨询与映射：collector/manager 不参与，可传 null
        return new AgentDiagnosis(null, null, null, new com.jujin.agent.storage.evidence.EvidenceGateway(List.of()), List.of(a));
    }

    private FlowContext ctx() {
        var ctx = FlowContext.of();
        // 唯一标的：分析师缓存按 code+role+日期 落盘，重复跑同一 code 会命中上一次的缓存
        // （第一次跑通、第二次 analyzed=0 —— 这正是缓存生效的证据，但会掩盖被测行为）
        ctx.put(KEY.CODE, "AGENT-PROBE-" + System.nanoTime());
        ctx.put(KEY.MARKET, Market.CN);
        ctx.put(KEY.ACCOUNT_ID, "local");
        ctx.put(KEY.INVEST_STYLE_ID, "value");
        return ctx;
    }

    /** 咨询一次完整分析：跑起来、写进 ctx、把结论回灌给模型，并记账。 */
    @Test
    void consultRunsTheNodeAndFeedsTheConclusionBack() {
        var a = new FakeAnalyst();
        var ledger = new AgentDiagnosis.Ledger();
        var ctx = ctx();

        String answer = agent(a).consult(ctx, ledger, Map.of("role", "analyst_technical"));

        assertEquals(1, a.analyzed.get(), "consult（无 question）= 完整跑一遍该维度");
        assertEquals("估值有安全边际，等回踩", NodeOutput.output(ctx, "analyst_technical"),
            "结论要写进 ctx —— 最终报告里这一维才有内容");
        assertTrue(answer.contains("技术面") && answer.contains("估值有安全边际"),
            "回灌给模型的是可读结论：" + answer);
        assertEquals(List.of("analyst_technical"), ledger.entries);
    }

    /** 带 question 的咨询 → 走追问，不重复跑全量。 */
    @Test
    void consultWithAQuestionUsesAsk() {
        var a = new FakeAnalyst();
        var ledger = new AgentDiagnosis.Ledger();

        String answer = agent(a).consult(ctx(), ledger,
            Map.of("role", "analyst_technical", "question", "量比怎么解释？"));

        assertEquals(1, a.asked.get());
        assertEquals(0, a.analyzed.get(), "追问不该把整个维度重跑一遍");
        assertTrue(answer.contains("技术面答：量比怎么解释？"));
        assertEquals(List.of("analyst_technical·追问"), ledger.entries);
    }

    /** 预算用尽：不再跑分析师，只回一句"收敛吧"。 */
    @Test
    void budgetExhaustionStopsConsultingWithoutCallingTheAnalyst() {
        var a = new FakeAnalyst();
        var ledger = new AgentDiagnosis.Ledger();
        ledger.count = AgentDiagnosis.MAX_CONSULTS;

        String answer = agent(a).consult(ctx(), ledger, Map.of("role", "analyst_technical"));

        assertEquals(0, a.analyzed.get(), "预算用尽时不能再花一次模型调用");
        assertTrue(answer.contains("预算已用尽"), answer);
        assertEquals(AgentDiagnosis.MAX_CONSULTS, ledger.count, "用尽后计数不再增长");
    }

    /** 不认识的 role：说清楚有哪些可用，而不是静默失败。 */
    @Test
    void unknownRoleListsWhatIsAvailable() {
        var ledger = new AgentDiagnosis.Ledger();
        String answer = agent(new FakeAnalyst()).consult(ctx(), ledger, Map.of("role", "nobody"));

        assertTrue(answer.contains("未知分析师") && answer.contains("analyst_technical"), answer);
        assertEquals(0, ledger.count);
    }

    /** 结果映射：仓位压到风格上限；看多却零仓 → 降级 HOLD 并标注。 */
    @Test
    void commitAppliesTheSameGuardsAsTheDagPm() {
        var agent = agent(new FakeAnalyst());
        var ctx = ctx();
        var d = JsonUtils.parseObject("""
            {"llm_pm_decision":"BUY","llm_pm_confidence":130,"llm_pm_position":0,
             "llm_pm_reasoning":"理由","llm_pm_risk":"风险","llm_pm_exit_plan":"退出",
             "llm_pm_stockholders_plan":"建仓","llm_pm_invalidation":[]}
            """);

        agent.commit(ctx, d);

        assertEquals("HOLD", ctx.getAs(KEY.PM_DECISION), "看多却零仓 = 自相矛盾，按纪律改判");
        assertTrue(ctx.<String>getAs(KEY.PM_REASONING).startsWith("[一致性降级"));
        assertEquals("100", ctx.getAs(KEY.PM_CONFIDENCE), "置信度 clamp 到 0-100");
        assertEquals("0", ctx.getAs(KEY.PM_POSITION));

        // 正常 BUY + 超上限仓位 → 压到价值风格的仓位上限
        var ctx2 = ctx();
        var d2 = JsonUtils.parseObject("""
            {"llm_pm_decision":"BUY","llm_pm_confidence":70,"llm_pm_position":95,
             "llm_pm_reasoning":"理由","llm_pm_risk":"风险","llm_pm_exit_plan":"退出",
             "llm_pm_stockholders_plan":"建仓","llm_pm_invalidation":[]}
            """);
        agent.commit(ctx2, d2);
        int pos = Integer.parseInt(ctx2.getAs(KEY.PM_POSITION));
        int cap = com.jujin.agent.assess.core.InvestStyle.of("value").risk().maxPositionPct();
        assertEquals(cap, pos, "仓位必须压到风格上限 " + cap + "%");
        assertEquals("BUY", ctx2.getAs(KEY.PM_DECISION));
    }
    /**
     * 额外工具面（联网检索）由**装配层**注入 —— 不在 assess 里预先筛。
     *
     * <p>参照 Cindy 的「Agent 与用户同权」：能力全面放开，限制放在权限维度。
     * 这里要钉的是：传进来的贡献器真的被应用，而且不会挤掉内置工具。
     */
    @Test
    void extraToolsFromTheDeliveryLayerAreRegistered() {
        var manager = new ResearchManager(null, null, null, null, null, null);
        var agent = new AgentDiagnosis(null, manager, null, new com.jujin.agent.storage.evidence.EvidenceGateway(List.of()), List.of(new FakeAnalyst()));
        var ledger = new AgentDiagnosis.Ledger();

        var reg = agent.registryFor(ctx(), "600519", Market.CN, ledger,
            new com.jujin.agent.storage.evidence.EvidenceLedger(),
            (r, ev) -> r.register(com.jujin.agent.assess.core.ToolSpecs.tool("web_search",
                "probe", com.jujin.agent.runtime.core.Sensitivity.NETWORK,
                Map.of("query", Map.of("type", "string")), List.of("query"),
                args -> "probe")));

        var names = reg.specs().stream().map(com.jujin.agent.runtime.core.ToolSpec::name).toList();
        assertTrue(names.contains("web_search"), "装配层给的工具必须进来：" + names);
        assertTrue(names.contains("consult_analyst"), "内置咨询不能被挤掉：" + names);
        assertTrue(names.contains("ask_analyst"), "经理那套工具仍然在：" + names);
    }

    /** `get_market_data`：结构化取数走网关，输出带 [E#]，默认取当前标的。 */
    @Test
    void marketDataToolReadsThroughTheGateway() {
        var marketSource = new com.jujin.agent.storage.evidence.EvidenceSource() {
            @Override public String id() { return "market:data"; }
            @Override public com.jujin.agent.storage.evidence.SourceKind kind() {
                return com.jujin.agent.storage.evidence.SourceKind.LOCAL;
            }
            @Override public com.jujin.agent.storage.evidence.RetrievalMode mode() {
                return com.jujin.agent.storage.evidence.RetrievalMode.STRUCTURED;
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.CostTier cost() {
                return com.jujin.agent.runtime.core.CostTier.FREE;
            }
            @Override public Readiness readiness() { return Readiness.yes(); }
            @Override public com.jujin.agent.storage.evidence.EvidenceResult retrieve(
                    com.jujin.agent.storage.evidence.EvidenceQuery q,
                    com.jujin.agent.storage.evidence.EvidenceScope s) {
                assertEquals("600519", q.structured().get("code"), "默认标的要带上");
                assertEquals("KLINE_DAILY", q.structured().get("topic"));
                return com.jujin.agent.storage.evidence.EvidenceResult.ok(List.of(
                    new com.jujin.agent.storage.evidence.Evidence("market:data", "600519 KLINE_DAILY",
                        "market:KLINE_DAILY:600519:local", "收盘 12.49", java.time.LocalDate.of(2026, 11, 10),
                        java.time.Instant.now(), null, "cred:8", false, "daily-kline")));
            }
        };
        var manager = new ResearchManager(null, null, null, null, null, null);
        var agent = new AgentDiagnosis(null, manager, null,
            new com.jujin.agent.storage.evidence.EvidenceGateway(List.of(marketSource)),
            List.of(new FakeAnalyst()));
        var ledger = new AgentDiagnosis.Ledger();
        var evLedger = new com.jujin.agent.storage.evidence.EvidenceLedger();
        var reg = agent.registryFor(ctx(), "600519", Market.CN, ledger, evLedger, null);

        String out = reg.invoke("get_market_data", Map.of("topic", "KLINE_DAILY")).text();

        assertTrue(out.contains("本地结构化数据"), out);
        assertTrue(out.contains("[E1]"), "证据要编号：" + out);
        assertTrue(out.contains("收盘 12.49"), out);
        assertEquals(1, evLedger.size(), "账本要记到这次取数");

        // 缺必填参数由工具注册表拦下（schema 里 topic 是 required），不会进到工具体
        var ex = assertThrows(RuntimeException.class,
            () -> reg.invoke("get_market_data", Map.of()));
        assertTrue(String.valueOf(ex.getMessage()).contains("topic"), ex.getMessage());
    }

}
