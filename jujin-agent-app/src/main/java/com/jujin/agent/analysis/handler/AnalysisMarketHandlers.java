package com.jujin.agent.analysis.handler;

import com.jujin.agent.analyst.*;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.jujin.agent.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.agent.analysis.handler.AnalysisSerialization.Serialize.eventMap;
import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * US/HK diagnosis routes.
 */
public final class AnalysisMarketHandlers {

    private AnalysisMarketHandlers() {}

    public static final class UsDiagnoseStream implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStoreV2 store;
        public UsDiagnoseStream(@Inject DiagnosisEngine graph, @Inject DiagnosisStoreV2 store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                var result = streamDiagnosis(graph, ctx, Market.US, emitter);
                store.save(result, Market.US);
            }
        }
    }

    public static final class HkDiagnoseStream implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStoreV2 store;
        public HkDiagnoseStream(@Inject DiagnosisEngine graph, @Inject DiagnosisStoreV2 store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                var result = streamDiagnosis(graph, ctx, Market.HK, emitter);
                store.save(result, Market.HK);
            }
        }
    }

    public static final class UsDiagnose implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStoreV2 store;
        public UsDiagnose(@Inject DiagnosisEngine graph, @Inject DiagnosisStoreV2 store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var result = runDiagnosis(graph, ctx, Market.US);
            store.save(result, Market.US);
            ctx.sendJson(200, result);
        }
    }

    public static final class HkDiagnose implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStoreV2 store;
        public HkDiagnose(@Inject DiagnosisEngine graph, @Inject DiagnosisStoreV2 store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var result = runDiagnosis(graph, ctx, Market.HK);
            store.save(result, Market.HK);
            ctx.sendJson(200, result);
        }
    }

    private static DiagnosisResult streamDiagnosis(DiagnosisEngine graph, HttpContext ctx, Market market, SseEmitter emitter) {
        String mode = queryParam(ctx, "mode");
        String investStyle = queryParam(ctx, "investStyle");
        var heartbeat = Executors.newSingleThreadScheduledExecutor();
        heartbeat.scheduleAtFixedRate(() -> {
            synchronized (emitter) {
                try { emitter.send(": heartbeat\n\n"); } catch (Exception ignored) { heartbeat.shutdown(); }
            }
        }, 15, 15, TimeUnit.SECONDS);
        DiagnosisEvent.Listener listener = event -> {
            synchronized (emitter) {
                try { emitter.send(JsonUtils.stringify(eventMap(event))); } catch (Exception ignored) {}
            }
        };
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, pathVar));
        DiagnosisResult result;
        if ("light".equals(mode)) result = graph.diagnoseLight(ticker, market, listener, investStyle);
        else result = graph.diagnose(ticker, market, listener, investStyle);
        heartbeat.shutdown();
        return result;
    }

    private static DiagnosisResult runDiagnosis(DiagnosisEngine graph, HttpContext ctx, Market market) {
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, pathVar));
        String mode = queryParam(ctx, "mode");
        String investStyle = queryParam(ctx, "investStyle");
        return "light".equals(mode) ? graph.diagnoseLight(ticker, market, null, investStyle)
            : graph.diagnose(ticker, market, null, investStyle);
    }
}
