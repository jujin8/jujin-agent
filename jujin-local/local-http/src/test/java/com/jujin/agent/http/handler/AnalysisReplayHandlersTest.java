package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.assess.run.DiagnosisReplayRunService;
import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.assess.engine.DiagnosisReplayPort;
import com.jujin.agent.assess.engine.DiagnosisReplayService;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.runtime.run.RunCancellations;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.db.FileRunStore;
import com.jujin.agent.local.storage.object.FileObjectStorage;
import com.jujin.agent.http.support.ApiException;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 重放提交端点的契约：202 + runId + 预算估算；状态按账户隔离。 */
class AnalysisReplayHandlersTest {

    private static final LocalDate FROM = LocalDate.of(2026, 10, 1);
    private static final LocalDate TO = LocalDate.of(2026, 11, 18);

    private static final class FakeReplay implements DiagnosisReplayPort {
        @Override public int plannedDays(String code, Market market, LocalDate from, LocalDate to) {
            return 3;
        }

        @Override public DiagnosisReplayService.ReplayStats run(String code, Market market,
                LocalDate from, LocalDate to, StepSink sink) {
            var rows = List.of(new DiagnosisReplayService.ReplayResult(from, Decision.BUY,
                60, 50, BigDecimal.TEN, BigDecimal.valueOf(11), BigDecimal.ONE, true));
            if (sink != null) { sink.beforeDay(0, 1, from); sink.afterDay(1, 1, from); }
            return new DiagnosisReplayService.ReplayStats(1, 1, 0, 1.0, 0.1, 0.1, 0, rows);
        }
    }

    private static final class FakeCtx {
        final String pathValue;
        final Map<String, String> query;
        Integer status;
        String json;

        FakeCtx(String pathValue, Map<String, String> query) {
            this.pathValue = pathValue;
            this.query = query;
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathValue);
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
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

    private record Fixture(DiagnosisReplayRunService service, RunStore runs) {}

    private static Fixture fixture(Path home) {
        var runs = new FileRunStore(home);
        return new Fixture(new DiagnosisReplayRunService(new FakeReplay(), runs,
            new RunCancellations(), new FileObjectStorage(home)), runs);
    }

    private static void as(String account, org.junit.jupiter.api.function.Executable body)
            throws Throwable {
        RequestContext.run(RequestAccount.local(account), () -> {
            try { body.execute(); } catch (Throwable t) { throw new RuntimeException(t); }
        });
    }

    private static int statusOf(String account, org.junit.jupiter.api.function.Executable body) {
        try {
            as(account, body);
            return 200;
        } catch (RuntimeException e) {
            if (e.getCause() instanceof ApiException api) return api.status();
            throw e;
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    /** 等后台执行线程收尾，否则 @TempDir 清理会和 run 文件写入竞争。 */
    private static void awaitTerminal(RunStore runs, com.jujin.agent.runtime.run.RunId id)
            throws InterruptedException {
        for (int i = 0; i < 300; i++) {
            if (runs.get(id).orElseThrow().terminal()) return;
            Thread.sleep(10);
        }
        fail("后台 run 未在 3s 内结束: " + id);
    }

    @Test
    void submitReturns202WithRunIdAndBudget(@TempDir Path home) throws Throwable {
        var f = fixture(home);
        var ctx = new FakeCtx("600519", Map.of("from", FROM.toString(), "to", TO.toString()));

        as("acc-a", () -> new AnalysisReplayHandlers.SubmitOne(f.service(),
            new RequestAccounts(null)).handle(ctx.proxy()));

        assertEquals(202, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("runId"), ctx.json);
        assertTrue(ctx.json.contains("\"estimatedDiagnoses\":3"), ctx.json);
        assertTrue(ctx.json.contains("/api/diagnosis-replay/runs/"), ctx.json);
        assertEquals(1, f.runs().recent("acc-a", 10).size(), "提交必须落一条 run");
        awaitTerminal(f.runs(), f.runs().recent("acc-a", 10).get(0).id());
    }

    @Test
    void statusOfAnotherAccountIs404(@TempDir Path home) throws Throwable {
        var f = fixture(home);
        var submission = f.service().submit("acc-a", new DiagnosisReplayRunService.Request(
            Market.CN, List.of("600519"), FROM, TO));

        var ctx = new FakeCtx(submission.handle().id().value(), Map.of());
        var handler = new AnalysisReplayHandlers.Status(f.service(), new RequestAccounts(null));

        assertEquals(404, statusOf("acc-b", () -> handler.handle(ctx.proxy())),
            "B 不能查询 A 的重放结果");
        assertEquals(200, statusOf("acc-a", () -> handler.handle(ctx.proxy())));
        awaitTerminal(f.runs(), submission.handle().id());
    }

    @Test
    void cancelOfFinishedRunReturns409(@TempDir Path home) throws Throwable {
        var f = fixture(home);
        var submission = f.service().submit("acc-a", new DiagnosisReplayRunService.Request(
            Market.CN, List.of("600519"), FROM, TO));
        var id = submission.handle().id();
        for (int i = 0; i < 200; i++) {
            if (f.runs().get(id).orElseThrow().terminal()) break;
            Thread.sleep(10);
        }
        assertTrue(f.runs().get(id).orElseThrow().terminal(),
            "等 run 结束再测 409，实际状态: " + f.runs().get(id).orElseThrow().status());

        var ctx = new FakeCtx(id.value(), Map.of());
        var handler = new AnalysisReplayHandlers.Cancel(f.service(), new RequestAccounts(null));
        as("acc-a", () -> handler.handle(ctx.proxy()));
        assertEquals(409, ctx.status, ctx.json);
    }
}
