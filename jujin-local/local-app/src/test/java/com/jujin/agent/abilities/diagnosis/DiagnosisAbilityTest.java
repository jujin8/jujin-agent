package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.run.DiagnosisRunService;

import com.jujin.agent.assess.assembly.AnalyseGraph;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolSpec;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `deep_diagnosis` 的边界 —— 这里测的不是 DAG 算得对不对（那是集成测试），
 * 而是**工具契约**：档位默认、数量上限、失败语义。
 *
 * <p>用动态代理伪造 {@link AnalyseGraph}：不需要真跑 39 节点，但能精确观察
 * "工具到底调了哪个方法" —— 这正是"默认 light"这类约定的验证方式。
 */
class DiagnosisAbilityTest {

    /** 端口假实现：记录档位、可设失败/空结果。 */
    private static final class FakePort implements com.jujin.agent.assess.engine.DiagnosisPort {
        final List<String> calls = new ArrayList<>();
        final Set<String> failCodes = new HashSet<>();
        boolean fail;
        boolean nullResult;
        DiagnosisResult result = sample();

        @Override public DiagnosisResult light(String account, String code, Market market, String style,
                                              com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
            calls.add("light");
            if (fail || failCodes.contains(code)) throw new IllegalStateException("数据不足");
            return nullResult ? null : result;
        }

        @Override public DiagnosisResult full(String account, String code, Market market, String style,
                                             com.jujin.agent.assess.core.DiagnosisEvent.Listener l) {
            calls.add("full");
            if (fail) throw new IllegalStateException("数据不足");
            return nullResult ? null : sample();
        }

        static DiagnosisResult sample() {
            return new DiagnosisResult("600519", "贵州茅台", "2026-11-05",
                DiagnosisResult.Decision.BUY, BigDecimal.valueOf(82), "估值合理，维持买入",
                List.of(), "辩论摘要", "计划", "交易方案", "风险摘要",
                BigDecimal.valueOf(30), "回调超 15%", "跌破成本 20% 止损", "分三批建仓", null, "[]", false, "");
        }

        /** 构造 7 位分析师里 valid 位有效的结果；失败位用真实哨兵文本。 */
        static DiagnosisResult withCoverage(int valid, boolean degraded) {
            var reports = new ArrayList<DiagnosisResult.AnalystReport>();
            for (int i = 0; i < 7; i++) {
                boolean ok = i < valid;
                reports.add(new DiagnosisResult.AnalystReport("role" + i,
                    ok ? "有效分析（" + i + "）" : "新闻分析暂不可用", "neutral", 50));
            }
            var s = sample();
            return new DiagnosisResult(s.ticker(), s.tickerName(), s.date(), s.decision(),
                s.confidence(), s.reasoning(), reports, s.debateSummary(), s.investmentPlan(),
                s.tradingPlan(), s.riskDebateSummary(), s.position(), s.risk(), s.exitPlan(),
                s.stockholdersPlan(), s.stockInfo(), s.invalidation(), degraded,
                degraded ? "7 位分析师中 6 位失败" : "");
        }
    }

    private static ToolRegistry reg(FakePort g) {
        var r = new ToolRegistry();
        r.registerAll(new DiagnosisAbility(g).toolsFor(com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
        return r;
    }

    /** **默认 light** —— 不给 depth 就走便宜的；让"贵"成为显式选择。 */
    @Test
    void defaultsToLight() {
        var g = new FakePort();
        reg(g).invoke("deep_diagnosis", Map.of("codes", "600519"));
        assertEquals(List.of("light"), g.calls);
    }

    /** full 是显式选择 —— 但它现在**提交 run 而不是同步等结果**，所以断言的是返回 runId。 */
    @Test
    void fullIsExplicitChoice_andBecomesARun(@org.junit.jupiter.api.io.TempDir java.nio.file.Path home)
            throws Exception {
        var g = new FakePort();
        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var runs = new DiagnosisRunService(g, store, new com.jujin.agent.runtime.run.RunCancellations());
        var reg = new ToolRegistry();
        reg.registerAll(new DiagnosisAbility(g, null, runs).toolsFor(com.jujin.agent.runtime.tool.AbilityContext.local("CN")));

        var result = reg.invoke("deep_diagnosis", Map.of("codes", "600519", "depth", "full"));
        String out = result.text();

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.OK, result.status());
        assertTrue(out.contains("runId="), out);
        assertTrue(out.contains("get_task_status"), "要告诉模型怎么取结果: " + out);
        // 等后台线程收尾，避免 @TempDir 清理竞态
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && store.nonTerminal().size() > 0) {
            Thread.sleep(10);
        }
    }

    /** agent 档：没有 run 服务明确拒绝；多只明确拒绝；未装配 AgentDiagnosis 也不假成功。 */
    @Test
    void agentWithoutRunServiceOrWithMultipleCodes_isExplicitlyRejected(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path home) throws Exception {
        var g = new FakePort();
        var noRun = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519", "depth", "agent"));
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, noRun.status());
        assertTrue(noRun.text().contains("run 服务"), noRun.text());

        var store = new com.jujin.agent.local.storage.db.FileRunStore(home, java.time.Clock.systemUTC());
        var runs = new DiagnosisRunService(g, store, new com.jujin.agent.runtime.run.RunCancellations());
        var reg = new ToolRegistry();
        reg.registerAll(new DiagnosisAbility(g, null, runs)
            .toolsFor(com.jujin.agent.runtime.tool.AbilityContext.local("CN")));
        var multi = reg.invoke("deep_diagnosis",
            Map.of("codes", "600519,000858", "depth", "agent"));
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, multi.status());
        assertTrue(multi.text().contains("只支持 1 只"), multi.text());

        var missingAgent = reg.invoke("deep_diagnosis",
            Map.of("codes", "600519", "depth", "agent"));
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, missingAgent.status());
        assertTrue(missingAgent.text().contains("未装配"), missingAgent.text());
        assertTrue(g.calls.isEmpty(), "agent 模式不能退回同步诊断");
    }

    /** 没有 run 服务时：**明确拒绝**，而不是悄悄退回同步（那会把"占用本轮"藏起来）。 */
    @Test
    void fullWithoutRunService_isExplicitlyRejected() {
        var g = new FakePort();
        String out = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519", "depth", "full")).text();

        assertTrue(out.contains("run 服务"), out);
        assertTrue(out.contains("light"), "要给出可用的替代: " + out);
        assertTrue(g.calls.isEmpty(), "不该有任何同步诊断调用");
    }

    /** 数量上限与 web 层同口径（5 只），且**显式拒绝而非静默截断**。 */
    @Test
    void overLimitIsRejectedNotTruncated() {
        var g = new FakePort();
        String out = reg(g).invoke("deep_diagnosis",
            Map.of("codes", "1,2,3,4,5,6")).text();

        assertTrue(out.contains("一次最多 5 只"), out);
        assertTrue(out.contains("screen_stocks"), "要给替代路径: " + out);
        assertTrue(g.calls.isEmpty(), "超限时一次都不应调用");
    }

    @Test
    void exactlyFiveIsAllowed() {
        var g = new FakePort();
        String out = reg(g).invoke("deep_diagnosis", Map.of("codes", "1,2,3,4,5")).text();
        assertEquals(5, g.calls.size());
        assertFalse(out.contains("一次最多"), out);
    }

    /** 多代码分隔符（中英文逗号/顿号/空格）与去重。 */
    @Test
    void parsesSeparatorsAndDedupes() {
        var g = new FakePort();
        reg(g).invoke("deep_diagnosis", Map.of("codes", "600519，000858、600519 601318"));
        assertEquals(3, g.calls.size(), "重复代码应去重");
    }

    /** 空白 codes 由注册表在进工具前拒（与其它工具同一层纪律）。 */
    @Test
    void blankCodesRejectedBeforeTool() {
        var g = new FakePort();
        var e = assertThrows(com.jujin.agent.runtime.tool.ToolRegistry.MissingToolArgsException.class,
            () -> reg(g).invoke("deep_diagnosis", Map.of("codes", "  ")));
        assertEquals(List.of("codes"), e.missing());
        assertTrue(g.calls.isEmpty(), "被拒时一次都不应调用诊断");
    }

    /** 只给分隔符（非空白但切完为空）→ 工具自己兜住，回人话。 */
    @Test
    void separatorOnlyCodes_handledByTool() {
        var g = new FakePort();
        assertTrue(reg(g).invoke("deep_diagnosis", Map.of("codes", ",,，、")).text()
            .contains("没有可诊断"));
        assertTrue(g.calls.isEmpty());
    }

    /** 结果要给决策所需的关键字段（决策/置信度/仓位/理由/风险/退出计划）。 */
    @Test
    void resultCarriesDecisionEssentials() {
        var g = new FakePort();
        String out = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519")).text();

        assertTrue(out.contains("BUY"), out);
        assertTrue(out.contains("置信度：82%"), out);
        assertTrue(out.contains("建议仓位：30%"), out);
        assertTrue(out.contains("理由：估值合理"), out);
        assertTrue(out.contains("核心风险：回调超 15%"), out);
        assertTrue(out.contains("退出计划"), out);
        assertTrue(out.contains("耗时"), "要带耗时（成本可感知）: " + out);
    }

    /** light 失败时不该建议再用 light（那是死循环式建议）。 */
    @Test
    void lightFailureSuggestsDataCheckNotLight() {
        var g = new FakePort();
        g.fail = true;
        String out = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519")).text();
        assertTrue(out.contains("缺数据") || out.contains("稍后重试"), out);
    }

    /** 返回 null 不算"没有风险"，要明确标注。 */
    @Test
    void nullResultIsFlagged() {
        var g = new FakePort();
        g.nullResult = true;
        String out = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519")).text();
        assertTrue(out.contains("未返回结果"), out);
        assertTrue(out.contains("不算作"), "要说清这不是「没有风险」: " + out);
    }

    /** 分析师覆盖不足：有结论，但只能算 PARTIAL（不是完整诊断）。 */
    @Test
    void partialCoverageIsPartial() {
        var g = new FakePort();
        g.result = FakePort.withCoverage(6, false);
        var r = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519"));

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.PARTIAL, r.status());
        assertEquals(1, r.succeeded());
        assertEquals(0, r.failed());
        assertTrue(r.text().contains("分析覆盖：6/7"), r.text());
        assertTrue(r.text().contains("仅供参考"), r.text());
    }

    /** 降级（6/7 失败、PM 说"没资格判断"）：不是成功，也不是普通 PARTIAL。 */
    @Test
    void degradedIsFailed() {
        var g = new FakePort();
        g.result = FakePort.withCoverage(1, true);
        var r = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519"));

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, r.status());
        assertEquals(0, r.succeeded());
        assertEquals(1, r.failed());
        assertTrue(r.text().contains("不构成决策建议"), r.text());
    }

    /** 7 位全废但未标 degraded：仍然没有可用结论，按 FAILED。 */
    @Test
    void zeroCoverageIsFailed() {
        var g = new FakePort();
        g.result = FakePort.withCoverage(0, false);
        var r = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519"));

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("没有有效分析师结论"), r.text());
    }

    /** 多只里一只正常、一只失败 → 整体 PARTIAL，计数如实。 */
    @Test
    void mixedCodeOutcomeIsPartial() {
        var g = new FakePort();
        g.failCodes.add("000858");
        var r = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519,000858"));

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.PARTIAL, r.status());
        assertEquals(1, r.succeeded());
        assertEquals(1, r.failed());
        assertTrue(r.text().contains("诊断失败"), r.text());
    }

    /** 全部失败 → FAILED（不能伪装成"没有风险"）。 */
    @Test
    void allCodesFailedIsFailed() {
        var g = new FakePort();
        g.fail = true;
        var r = reg(g).invoke("deep_diagnosis", Map.of("codes", "600519,000858"));

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, r.status());
        assertEquals(0, r.succeeded());
        assertEquals(2, r.failed());
    }

    @Test
    void schemaDeclaresDepthEnum() {
        var spec = reg(new FakePort()).specs().get(0);
        @SuppressWarnings("unchecked")
        var props = (Map<String, Object>) spec.parametersSchema().get("properties");
        @SuppressWarnings("unchecked")
        var depth = (Map<String, Object>) props.get("depth");
        assertEquals(List.of("light", "full", "agent"), depth.get("enum"));
        assertTrue(spec.description().contains("27"), "说明里要写清 full 的调用成本: " + spec.description());
        assertTrue(spec.description().contains("agent"), "要说明 agent 档的边界: " + spec.description());
    }
}
