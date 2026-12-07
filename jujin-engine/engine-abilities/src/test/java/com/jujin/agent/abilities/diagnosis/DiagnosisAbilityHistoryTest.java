package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.assess.store.DiagnosisStorePort;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** get_diagnosis_history：读历史，不重跑诊断。 */
class DiagnosisAbilityHistoryTest {

    private static final DiagnosisPort NO_GRAPH = new DiagnosisPort() {
        @Override public DiagnosisResult light(String accountId, String code, Market market,
                                               String styleOverride, DiagnosisEvent.Listener listener) {
            return null;
        }
        @Override public DiagnosisResult full(String accountId, String code, Market market,
                                              String styleOverride, DiagnosisEvent.Listener listener) {
            return null;
        }
    };

    @Test
    void rendersSavedRatingWithDegradedReason() throws Exception {
        var row = row("600519", "贵州茅台", "2026-12-06", "BUY");
        row.put("confidence", 72);
        row.put("calibratedConfidence", 68);
        row.put("calibrationSamples", 41);
        row.put("position", 30);
        row.put("investStyle", "value");
        row.put("reasoning", "估值合理，长期逻辑未变");
        row.put("degraded", true);
        row.put("degradedReason", "两位分析师数据缺失");

        var result = invoke(store(List.of(row)), Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, result.status(), result.text());
        assertTrue(result.text().contains("BUY"), result.text());
        assertTrue(result.text().contains("置信 72%"), result.text());
        assertTrue(result.text().contains("校准 68%"), result.text());
        assertTrue(result.text().contains("样本 41"), result.text());
        assertTrue(result.text().contains("仓位 30%"), result.text());
        assertTrue(result.text().contains("DEGRADED"), result.text());
        assertTrue(result.text().contains("两位分析师数据缺失"), result.text());
        assertTrue(result.text().contains("估值合理"), result.text());
    }

    @Test
    void derivesQualityFromAnalystCoverage() throws Exception {
        var ok = row("600519", "贵州茅台", "2026-12-06", "BUY");
        ok.put("analystReports", reports(7));
        var partial = row("000001", "平安银行", "2026-12-05", "HOLD");
        partial.put("analystReports", reports(2));

        var result = invoke(store(List.of(ok, partial)), Map.of("limit", 2));

        assertTrue(result.text().contains("质量 OK"), result.text());
        assertTrue(result.text().contains("质量 PARTIAL(2/7)"), result.text());
    }

    @Test
    void crossStockHistoryUsesDateRangeAndFiltersStyle() throws Exception {
        var value = row("600519", "贵州茅台", "2026-12-06", "BUY");
        value.put("investStyle", "value");
        var momentum = row("000001", "平安银行", "2026-12-05", "HOLD");
        momentum.put("investStyle", "momentum");

        var result = invoke(store(List.of(value, momentum)),
            Map.of("style", "value", "days", 7));

        assertTrue(result.text().contains("600519"), result.text());
        assertFalse(result.text().contains("000001"), result.text());
        assertTrue(result.text().contains("最近 7 天"), result.text());
    }

    @Test
    void emptyHistoryIsAnAnswerNotAFailure() throws Exception {
        var result = invoke(store(List.of()), Map.of("code", "600519"));

        assertEquals(ToolStatus.OK, result.status(), result.text());
        assertTrue(result.text().contains("没有 600519 的诊断历史"), result.text());
    }

    @Test
    void missingStoreFailsExplicitly() throws Exception {
        var ability = new DiagnosisAbility(NO_GRAPH, null, null);
        var tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("get_diagnosis_history")).findFirst().orElseThrow();

        var result = tool.invoke(Map.of("code", "600519"));

        assertEquals(ToolStatus.FAILED, result.status());
        assertTrue(result.text().contains("未装配"), result.text());
    }

    @Test
    void rejectsNonPositiveLimit() throws Exception {
        var result = invoke(store(List.of()), Map.of("limit", 0));

        assertEquals(ToolStatus.FAILED, result.status());
        assertTrue(result.text().contains("limit"), result.text());
    }

    private static ToolResult invoke(DiagnosisStorePort store, Map<String, Object> args)
        throws Exception {
        var ability = new DiagnosisAbility(NO_GRAPH, null, null, store);
        Tool tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("get_diagnosis_history")).findFirst().orElseThrow();
        return tool.invoke(args);
    }

    private static Map<String, Object> row(String code, String name, String date, String decision) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", code);
        m.put("name", name);
        m.put("date", date);
        m.put("decision", decision);
        return m;
    }

    private static String reports(int coverage) {
        var sb = new StringBuilder("[");
        for (int i = 0; i < coverage; i++) {
            if (i > 0) sb.append(',');
            sb.append("{\"role\":\"a").append(i)
                .append("\",\"summary\":\"结论\",\"sentiment\":\"bullish\",\"confidence\":60}");
        }
        return sb.append(']').toString();
    }

    private static DiagnosisStorePort store(List<Map<String, Object>> rows) {
        return new DiagnosisStorePort() {
            @Override public void save(String accountId, DiagnosisResult result, Market market,
                                       String investStyle, String fingerprint) { }
            @Override public void save(String accountId, DiagnosisResult result, Market market,
                                       String investStyle) { }
            @Override public void save(String accountId, DiagnosisResult result, Market market) { }
            @Override public Optional<Map<String, Object>> loadLatest(String accountId, String code,
                                                                      Market market, String investStyle) {
                return Optional.empty();
            }
            @Override public Optional<Map<String, Object>> loadLatest(String accountId, StockIdentity stock,
                                                                      String investStyle) {
                return Optional.empty();
            }
            @Override public Optional<Map<String, Object>> findCached(String accountId, String code,
                                                                      Market market, String investStyle,
                                                                      String fingerprint) {
                return Optional.empty();
            }
            @Override public boolean existsToday(String accountId, String code, Market market,
                                                 String investStyle) {
                return false;
            }
            @Override public List<Map<String, Object>> loadRecent(String accountId, String code,
                                                                  Market market, String investStyle,
                                                                  int limit) {
                return new ArrayList<>(rows);
            }
            @Override public List<Map<String, Object>> loadRecent(String accountId, String code,
                                                                  Market market, int limit) {
                return new ArrayList<>(rows);
            }
            @Override public List<Map<String, Object>> query(String accountId, String code, int limit) {
                return new ArrayList<>(rows);
            }
            @Override public List<Map<String, Object>> queryRange(String accountId, LocalDate from,
                                                                  LocalDate to, int limit) {
                return new ArrayList<>(rows);
            }
        };
    }
}
