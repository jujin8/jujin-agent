package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.assess.profile.PmProfile;
import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.agent.http.support.ApiException;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.agent.storage.port.DecisionHistoryPort.DecisionRecord;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `GET /api/pm/{style}` 的**契约**：档案 + 判断史 + 口径说明。
 *
 * <p>重点不是"能返回 JSON"，而是三件会被误读的事：
 * 未回填必须是 {@code null} 而不是 0；胜率不足样本必须为 {@code null} 且说明原因；
 * 口径说明必须**随数据一起**返回（单独把一个 3 条样本的百分比摆出去就是误导）。
 */
class PmRoutesTest {

    private static final String ACC = "local";

    private static RequestAccounts accounts(Path dir) {
        return new RequestAccounts(new AccountStore(dir));
    }

    private static void handle(RouteHandler handler, HttpExchange ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> {
            handler.handle(ctx);
            return null;
        });
    }

    /** 只拦路由用到的四个方法。 */
    private static final class FakeCtx {
        final Map<String, String> pathVars = new java.util.HashMap<>();
        final Map<String, String> query = new java.util.HashMap<>();
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathVars.get((String) a[0]));
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "sendJson" -> {
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static DecisionRecord rec(String action, Double ret) {
        return new DecisionRecord(LocalDate.of(2026, 11, 3), "CN", "600519", "value",
            "value", action, 25, 0.79, ret == null ? null : 5, ret, null, null,
            ret == null ? null : Instant.parse("2026-11-10T00:00:00Z"), "OK", 7);
    }

    private static String render(List<DecisionRecord> records, @TempDir Path dir) throws Exception {
        var stub = (com.jujin.agent.storage.port.DecisionHistoryPort)
            (accountId, style, source, limit) -> records;
        var handler = new PmHandlers.Dossier(new PmProfile(stub), accounts(dir));
        var ctx = new FakeCtx();
        ctx.pathVars.put("style", "value");
        handle(handler, ctx.proxy());
        return ctx.json;
    }

    @Test
    void returnsProfileTimelineAndNotes(@TempDir Path dir) throws Exception {
        var json = render(List.of(rec("BUY", 0.031)), dir);

        assertTrue(json.contains("\"label\""), json);
        assertTrue(json.contains("价值逆向"), "身份要带出来: " + json);
        assertTrue(json.contains("\"coreBelief\""), json);
        assertTrue(json.contains("\"timeline\""), json);
        assertTrue(json.contains("\"notes\""), "口径必须随数据一起回: " + json);
        assertTrue(json.contains("未回填"), json);
    }

    /** 未回填的收益必须是 null —— 写成 0 会被下游当"零收益"拉低平均。 */
    @Test
    void unfilledDecisionHasNullReturn(@TempDir Path dir) throws Exception {
        var json = render(List.of(rec("BUY", null)), dir);

        assertTrue(json.contains("\"retAtHorizon\":null"), "未回填要显式 null: " + json);
        assertTrue(json.contains("\"backfilled\":false"), json);
    }

    /** 样本不足时不给胜率，并说明为什么。 */
    @Test
    void hitRateIsNullOrExplained(@TempDir Path dir) throws Exception {
        var json = render(List.of(rec("BUY", 0.05)), dir);

        assertTrue(json.contains("\"hitRate\":null"), "样本不足不该给百分比: " + json);
        assertTrue(json.contains("不给百分比") || json.contains("低于"), json);
    }

    /** ?account= 只能回显当前账户；不能用它读别人的档案。 */
    @Test
    void rejectsForeignAccountQuery(@TempDir Path dir) {
        var stub = (com.jujin.agent.storage.port.DecisionHistoryPort)
            (accountId, style, source, limit) -> List.of();
        var handler = new PmHandlers.Dossier(new PmProfile(stub), accounts(dir));
        var ctx = new FakeCtx();
        ctx.pathVars.put("style", "value");
        ctx.query.put("account", "family");

        var ex = assertThrows(ApiException.class, () -> handle(handler, ctx.proxy()));

        assertEquals(400, ex.status());
        assertTrue(ex.getMessage().contains("account"), ex.getMessage());
        assertNull(ctx.json, "不应读取任何账户档案");
    }

    /** 不认识的风格退回默认档，而不是报错或空档案。 */
    @Test
    void unknownStyleFallsBackToDefault(@TempDir Path dir) throws Exception {
        var stub = (com.jujin.agent.storage.port.DecisionHistoryPort)
            (accountId, style, source, limit) -> List.of();
        var handler = new PmHandlers.Dossier(new PmProfile(stub), accounts(dir));
        var ctx = new FakeCtx();
        ctx.pathVars.put("style", "no-such-style");
        handle(handler, ctx.proxy());

        assertNotNull(ctx.json, "应返回默认风格的档案");
        assertTrue(ctx.json.contains("\"profile\""), ctx.json);
    }
    /** 报告要能看出失败样本被排除，而不是把总数直接当可用样本。 */
    @Test
    void timelineAndSummaryExposeQuality(@TempDir Path dir) throws Exception {
        var failed = new DecisionRecord(LocalDate.of(2026, 11, 4), "CN", "600519", "value",
            "value", "HOLD", 0, 0.0, null, null, null, null, null, "FAILED", 0);
        var json = render(List.of(rec("BUY", 0.05), failed), dir);

        assertTrue(json.contains("\"quality\":\"FAILED\""), json);
        assertTrue(json.contains("\"coverage\":0"), json);
        assertTrue(json.contains("\"calibratedConfidence\":null"), "0 置信度不能伪装成校准值: " + json);
        assertTrue(json.contains("\"excluded\":1"), json);
        assertTrue(json.contains("\"qualityCounts\""), json);
        assertTrue(json.contains("质量不可用"), json);
    }

}
