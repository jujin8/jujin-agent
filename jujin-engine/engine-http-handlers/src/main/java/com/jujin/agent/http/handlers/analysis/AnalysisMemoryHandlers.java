package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.assess.engine.DiagnosisEngine;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;

import com.jujin.agent.storage.*;
import com.jujin.agent.http.dto.MemoryViews;
import com.jujin.agent.http.support.ApiSupport;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import static com.jujin.agent.http.support.ApiSupport.notFound;
import static com.jujin.agent.http.support.ApiSupport.marketParam;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;
import static com.jujin.agent.http.support.AnalysisSerialization.Serialize.decode;
import com.jujin.agent.storage.Market;

/**
 * Memory management routes.
 */
public final class AnalysisMemoryHandlers {

    private AnalysisMemoryHandlers() {}

    /** GET /api/memories — list all memories entries. */
    public static final class MemoryList implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public MemoryList(@Inject DiagnosisMemories memories, @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) { this.memories = memories; this.requestAccounts = requestAccounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var list = memories.forAccount(requestAccounts.id()).listEntries().stream()
                .map(e -> new MemoryViews.Entry(
                    e.ticker(), e.investStyle(), e.market(), e.date(), e.decision(),
                    e.confidence(), e.pending(),
                    e.rawReturn() != null ? e.rawReturn() : "",
                    e.alphaReturn() != null ? e.alphaReturn() : "",
                    e.holdingDays() != null ? e.holdingDays() : "",
                    e.reflection() != null ? e.reflection() : ""))
                .toList();
            ctx.sendJson(200, new MemoryViews.ListResult(list.size(), list));
        }
    }

    /** GET /api/memory/{code} — view a single memories entry. */
    public static final class MemoryGet implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public MemoryGet(@Inject DiagnosisMemories memories, @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) { this.memories = memories; this.requestAccounts = requestAccounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String investStyle = queryParam(ctx, "investStyle");
            var entry = memories.forAccount(requestAccounts.id()).getEntry(code, investStyle);
            if (entry == null) {
                throw notFound("无记忆条目: " + code);
            }
            ctx.sendJson(200, detail(entry));
        }
    }

    /** POST /api/memory/{code}/reflect — manually trigger reflection on pending entry. */
    public static final class MemoryReflect implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        private final DiagnosisEngine graph;
        public MemoryReflect(@Inject DiagnosisMemories memories,
                             @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts,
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
                ctx.sendJson(200, new MemoryViews.ReflectResult("Already resolved", false, detail(pending)));
                return;
            }
            graph.resolvePending(requestAccounts.id(), code, market, pending, pending.investStyle());
            var resolved = memories.forAccount(requestAccounts.id()).getEntry(code, pending.investStyle());
            // 复盘后重读可能拿不到（并发删除）—— 退回触发前的那条，至少别回一个空的 200
            ctx.sendJson(200, new MemoryViews.ReflectResult("Reflection complete", true,
                detail(resolved != null ? resolved : pending)));
        }
    }

    /** 记忆条目的唯一构造点（列表与单条共用同一空串口径）。 */
    private static MemoryViews.Detail detail(DiagnosisMemory.PastEntry e) {
        return new MemoryViews.Detail(
            e.ticker(), e.investStyle(), e.market(), e.date(), e.decision(),
            e.confidence(), e.position(),
            e.reasoning() != null ? e.reasoning() : "",
            e.pending(),
            e.rawReturn() != null ? e.rawReturn() : "",
            e.alphaReturn() != null ? e.alphaReturn() : "",
            e.holdingDays() != null ? e.holdingDays() : "",
            e.reflection() != null ? e.reflection() : "");
    }

    /** DELETE /api/memory/{code} — remove a memories entry. */
    public static final class MemoryDelete implements RouteHandler {
        private final DiagnosisMemories memories;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;
        public MemoryDelete(@Inject DiagnosisMemories memories, @Inject com.jujin.agent.http.support.RequestAccounts requestAccounts) { this.memories = memories; this.requestAccounts = requestAccounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String investStyle = queryParam(ctx, "investStyle");
            boolean existed = memories.forAccount(requestAccounts.id()).deleteEntry(code, investStyle);
            if (existed) ctx.sendJson(200, new MemoryViews.Message("Deleted memories for " + code));
            else throw notFound("无记忆条目: " + code);
        }
    }
}
