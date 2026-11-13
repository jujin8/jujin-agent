package com.jujin.agent.web.handler;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;

import com.jujin.agent.storage.*;
import com.jujin.agent.web.support.ApiSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.jujin.agent.web.support.ApiSupport.notFound;
import static com.jujin.agent.web.support.ApiSupport.marketParam;
import static com.jujin.agent.web.support.ApiSupport.pathVar;
import static com.jujin.agent.web.support.ApiSupport.queryParam;
import static com.jujin.agent.web.support.AnalysisSerialization.Serialize.decode;
import com.jujin.agent.storage.Market;

/**
 * Memory management routes.
 */
public final class AnalysisMemoryHandlers {

    private AnalysisMemoryHandlers() {}

    /** GET /api/memories — list all memories entries. */
    public static final class MemoryList implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        public MemoryList(@Inject DiagnosisMemories memories, @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) { this.memories = memories; this.requestAccounts = requestAccounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var list = memories.forAccount(requestAccounts.id()).listEntries().stream().map(e -> {
                var m = new LinkedHashMap<String, Object>();
                m.put("ticker", e.ticker()); m.put("investStyle", e.investStyle());
                m.put("market", e.market());
                m.put("date", e.date()); m.put("decision", e.decision());
                m.put("confidence", e.confidence()); m.put("pending", e.pending());
                m.put("rawReturn", e.rawReturn() != null ? e.rawReturn() : "");
                m.put("alphaReturn", e.alphaReturn() != null ? e.alphaReturn() : "");
                m.put("holdingDays", e.holdingDays() != null ? e.holdingDays() : "");
                m.put("reflection", e.reflection() != null ? e.reflection() : "");
                return m;
            }).toList();
            ctx.sendJson(200, Map.of("count", list.size(), "entries", list));
        }
    }

    /** GET /api/memory/{code} — view a single memories entry. */
    public static final class MemoryGet implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        public MemoryGet(@Inject DiagnosisMemories memories, @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) { this.memories = memories; this.requestAccounts = requestAccounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String investStyle = queryParam(ctx, "investStyle");
            var entry = memories.forAccount(requestAccounts.id()).getEntry(code, investStyle);
            if (entry == null) {
                throw notFound("无记忆条目: " + code);
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("ticker", entry.ticker()); m.put("investStyle", entry.investStyle());
            m.put("date", entry.date());
            m.put("decision", entry.decision()); m.put("confidence", entry.confidence());
            m.put("position", entry.position()); m.put("reasoning", entry.reasoning());
            m.put("pending", entry.pending());
            m.put("rawReturn", entry.rawReturn() != null ? entry.rawReturn() : "");
            m.put("alphaReturn", entry.alphaReturn() != null ? entry.alphaReturn() : "");
            m.put("holdingDays", entry.holdingDays() != null ? entry.holdingDays() : "");
            m.put("reflection", entry.reflection() != null ? entry.reflection() : "");
            ctx.sendJson(200, m);
        }
    }

    /** POST /api/memory/{code}/reflect — manually trigger reflection on pending entry. */
    public static final class MemoryReflect implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        private final DiagnosisEngine graph;
        public MemoryReflect(@Inject DiagnosisMemories memories,
                             @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts,
                             @Inject DiagnosisEngine graph) {
            this.requestAccounts = requestAccounts;
            this.memories = memories; this.graph = graph;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String marketStr = queryParam(ctx, "market");
            String investStyle = queryParam(ctx, "investStyle");
            Market market = marketStr != null ? marketParam(marketStr) : Market.detect(code);
            var pending = memories.forAccount(requestAccounts.id()).getEntry(code, investStyle);
            if (pending == null) {
                throw notFound("无记忆条目: " + code);
            }
            if (!pending.pending()) {
                ctx.sendJson(200, Map.of("message", "Already resolved", "entry", Map.of(
                    "ticker", pending.ticker(), "rawReturn", pending.rawReturn(),
                    "reflection", pending.reflection())));
                return;
            }
            graph.resolvePending(requestAccounts.id(), code, market, pending, pending.investStyle());
            var resolved = memories.forAccount(requestAccounts.id()).getEntry(code, pending.investStyle());
            ctx.sendJson(200, Map.of("message", "Reflection complete",
                "rawReturn", resolved != null ? resolved.rawReturn() : "N/A",
                "alphaReturn", resolved != null ? resolved.alphaReturn() : "N/A",
                "reflection", resolved != null ? resolved.reflection() : "N/A"));
        }
    }

    /** DELETE /api/memory/{code} — remove a memories entry. */
    public static final class MemoryDelete implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.web.support.RequestAccounts requestAccounts;
        public MemoryDelete(@Inject DiagnosisMemories memories, @Inject com.jujin.agent.web.support.RequestAccounts requestAccounts) { this.memories = memories; this.requestAccounts = requestAccounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String investStyle = queryParam(ctx, "investStyle");
            boolean existed = memories.forAccount(requestAccounts.id()).deleteEntry(code, investStyle);
            if (existed) ctx.sendJson(200, Map.of("message", "Deleted memories for " + code));
            else throw notFound("无记忆条目: " + code);
        }
    }
}
