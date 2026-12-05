package com.jujin.agent.abilities.backtest;

import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class StockEventStudyToolTest {

    private static final LocalDate D0 = LocalDate.of(2026, 1, 1);

    @Test
    void declaresReadOnlyToolWithEventEnum() {
        var tool = tool(emptyKlines());
        assertEquals(Sensitivity.READ, tool.sensitivity());
        assertTrue(tool.whenToUse().contains("单票"));
        @SuppressWarnings("unchecked")
        var props = (Map<String, Object>) tool.parametersSchema().get("properties");
        assertTrue(props.containsKey("code"));
        assertTrue(props.containsKey("event"));
        assertEquals(List.of("code"), tool.parametersSchema().get("required"));
    }

    @Test
    void listStrategiesIncludesCapacityAndNoSeparateCapacityTool() throws Exception {
        var ability = new BacktestAbility(List.of());
        var tools = ability.toolsFor(AbilityContext.local("CN"));
        assertFalse(tools.stream().anyMatch(t -> t.name().equals("get_backtest_capacity")));
        var list = tools.stream().filter(t -> t.name().equals("list_strategies"))
            .findFirst().orElseThrow().invoke(Map.of());
        assertTrue(list.text().contains("未发现任何策略插件"), list.text());
        assertTrue(list.text().contains("回测能力边界："), list.text());
        assertTrue(list.text().contains("run_backtest"), list.text());
    }

    @Test
    void flatSeriesHasNoEventsButReportsWindow() throws Exception {
        var tool = tool(fakeKlines(series(70)));
        var r = tool.invoke(Map.of(
            "code", "600519", "event", "r2",
            "from", D0.plusDays(60).toString(),
            "to", D0.plusDays(69).toString()));

        assertEquals(com.jujin.agent.runtime.core.ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("艾古信号研究：600519"), r.text());
        assertTrue(r.text().contains("可判定交易日 10"), r.text());
        assertTrue(r.text().contains("没有触发该事件"), r.text());
    }

    @Test
    void missingBarsFailsWithReadableMessage() throws Exception {
        var r = tool(emptyKlines()).invoke(Map.of("code", "600519"));
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("没有 600519 的日线数据"), r.text());
    }

    @Test
    void rejectsNonCnUnknownEventAndBadCode() throws Exception {
        var cn = new BacktestAbility(List.of(), null, fakeKlines(series(70)), null);
        var us = cn.toolsFor(AbilityContext.local("US")).stream()
            .filter(t -> t.name().equals("aigu_signal_study")).findFirst().orElseThrow();
        var r = us.invoke(Map.of("code", "600519"));
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("只支持 CN"), r.text());

        var tool = tool(fakeKlines(series(70)));
        var badEvent = tool.invoke(Map.of("code", "600519", "event", "r9"));
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, badEvent.status());
        assertTrue(badEvent.text().contains("未知事件"), badEvent.text());

        var badCode = tool.invoke(Map.of("code", "AAPL"));
        assertEquals(com.jujin.agent.runtime.core.ToolStatus.FAILED, badCode.status());
        assertTrue(badCode.text().contains("6 位 A 股代码"), badCode.text());
    }

    // ── helpers ────────────────────────────────────────────

    private static com.jujin.agent.runtime.tool.Tool tool(KlineReadPort klines) {
        return new BacktestAbility(List.of(), null, klines, null)
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("aigu_signal_study")).findFirst().orElseThrow();
    }

    private static KlineReadPort emptyKlines() {
        return fakeKlines(List.of());
    }

    private static KlineReadPort fakeKlines(List<KLineBar> bars) {
        return new KlineReadPort() {
            @Override public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                                  LocalDate from, LocalDate to) {
                return bars;
            }
            @Override public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                                     LocalDate from, LocalDate to) {
                return bars;
            }
            @Override public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                                       LocalDate from, LocalDate to) {
                return List.of();
            }
            @Override public Optional<LocalDate> latestDate(String code, Market market,
                                                            KlinePeriod period) {
                return Optional.empty();
            }
            @Override public Optional<LocalDate> earliestDate(String code, Market market,
                                                              KlinePeriod period) {
                return Optional.empty();
            }
            @Override public long count(String code, Market market, KlinePeriod period) {
                return bars.size();
            }
        };
    }

    private static List<KLineBar> series(int n) {
        var out = new ArrayList<KLineBar>(n);
        double close = 10.0;
        for (int i = 0; i < n; i++) {
            out.add(bar(D0.plusDays(i), close));
        }
        return out;
    }

    private static KLineBar bar(LocalDate d, double close) {
        var c = BigDecimal.valueOf(close);
        return new KLineBar() {
            @Override public LocalDate date() { return d; }
            @Override public BigDecimal open() { return c; }
            @Override public BigDecimal high() { return c; }
            @Override public BigDecimal low() { return c; }
            @Override public BigDecimal close() { return c; }
            @Override public long volume() { return 1000; }
        };
    }
}
