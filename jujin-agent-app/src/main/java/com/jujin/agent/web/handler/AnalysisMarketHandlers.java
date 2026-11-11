package com.jujin.agent.web.handler;

import com.jujin.agent.assess.core.DiagnosisEvent;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.store.DiagnosisStore;

import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import static com.jujin.agent.web.support.ApiSupport.abortingListener;
import static com.jujin.agent.web.support.ApiSupport.isClientGone;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;
import static com.jujin.agent.web.support.AnalysisSerialization.Serialize.decode;
import static com.jujin.agent.web.support.AnalysisSerialization.Serialize.eventMap;

/**
 * US/HK diagnosis routes.
 */
public final class AnalysisMarketHandlers {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AnalysisMarketHandlers.class);

    private AnalysisMarketHandlers() {}

    public static final class UsDiagnoseStream implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStore store;
        private final com.jujin.agent.account.AccountStore accounts;
        public UsDiagnoseStream(@Inject DiagnosisEngine graph, @Inject DiagnosisStore store,
                  @Inject com.jujin.agent.account.AccountStore accounts) {
            this.graph = graph; this.store = store;
            this.accounts = accounts;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                DiagnosisResult result;
                try {
                    result = streamDiagnosis(graph, accounts, ctx, Market.US, emitter);
                } catch (RuntimeException e) {
                    if (isClientGone(e)) {
                        LOG.debug("client disconnected, US diagnosis aborted");
                        return;
                    }
                    throw e;
                }
                store.save(accounts.currentId(), result, Market.US);
            }
        }
    }

    public static final class HkDiagnoseStream implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStore store;
        private final com.jujin.agent.account.AccountStore accounts;
        public HkDiagnoseStream(@Inject DiagnosisEngine graph, @Inject DiagnosisStore store,
                  @Inject com.jujin.agent.account.AccountStore accounts) {
            this.graph = graph; this.store = store;
            this.accounts = accounts;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                DiagnosisResult result;
                try {
                    result = streamDiagnosis(graph, accounts, ctx, Market.HK, emitter);
                } catch (RuntimeException e) {
                    if (isClientGone(e)) {
                        LOG.debug("client disconnected, HK diagnosis aborted");
                        return;
                    }
                    throw e;
                }
                store.save(accounts.currentId(), result, Market.HK);
            }
        }
    }

    public static final class UsDiagnose implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStore store;
        private final com.jujin.agent.account.AccountStore accounts;
        public UsDiagnose(@Inject DiagnosisEngine graph, @Inject DiagnosisStore store,
                  @Inject com.jujin.agent.account.AccountStore accounts) {
            this.graph = graph; this.store = store;
            this.accounts = accounts;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var result = runDiagnosis(graph, accounts, ctx, Market.US);
            store.save(accounts.currentId(), result, Market.US);
            ctx.sendJson(200, result);
        }
    }

    public static final class HkDiagnose implements RouteHandler {
        private final DiagnosisEngine graph;
        private final DiagnosisStore store;
        private final com.jujin.agent.account.AccountStore accounts;
        public HkDiagnose(@Inject DiagnosisEngine graph, @Inject DiagnosisStore store,
                  @Inject com.jujin.agent.account.AccountStore accounts) {
            this.graph = graph; this.store = store;
            this.accounts = accounts;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var result = runDiagnosis(graph, accounts, ctx, Market.HK);
            store.save(accounts.currentId(), result, Market.HK);
            ctx.sendJson(200, result);
        }
    }

    private static DiagnosisResult streamDiagnosis(DiagnosisEngine graph,
            com.jujin.agent.account.AccountStore accounts, HttpContext ctx, Market market, SseEmitter emitter) {
        String mode = queryParam(ctx, "mode");
        String investStyle = queryParam(ctx, "investStyle");
        // SseEmitter.send() 已有内置 synchronized(this)，外层锁会阻塞
        // 心跳线程（15s : ping），导致代理/CDN 空闲超时断开连接。
        // 断线感知见 ApiSupport.abortingListener（断管即中止整图，不再烧 LLM）。
        DiagnosisEvent.Listener listener = abortingListener(emitter,
            event -> JsonUtils.stringify(eventMap(event)));
        String codeVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, codeVar));
        // 请求"到没到服务端"必须可判：排查"整个请求没下文"时，这一行是第一条证据
        // （2026-11-11 那次误判就卡在这里 —— 分不清是浏览器没发、还是服务端没接）。
        LOG.info("SSE 诊断请求到达 {} {} mode={}", market, ticker, mode);
        DiagnosisResult result;
        if ("light".equals(mode)) {
            result = graph.diagnoseLight(accounts.currentId(), ticker, market, listener, investStyle);
        }
        else result = graph.diagnose(accounts.currentId(), ticker, market, listener, investStyle);
        return result;
    }

    private static DiagnosisResult runDiagnosis(DiagnosisEngine graph,
            com.jujin.agent.account.AccountStore accounts, HttpContext ctx, Market market) {
        String codeVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, codeVar));
        String mode = queryParam(ctx, "mode");
        String investStyle = queryParam(ctx, "investStyle");
        return "light".equals(mode) ? graph.diagnoseLight(accounts.currentId(), ticker, market, null, investStyle)
            : graph.diagnose(accounts.currentId(), ticker, market, null, investStyle);
    }
}
