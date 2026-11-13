package com.jujin.agent.web.handler;

import com.jujin.agent.content.fetch.ContentQuality;
import com.jujin.agent.content.fetch.SsrfGuard;
import com.jujin.agent.content.fetch.WebFetcher;
import com.jujin.agent.content.search.SiteRegistry;
import com.jujin.agent.content.search.SiteSpec;
import com.jujin.agent.web.support.ApiException;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.web.support.ApiSupport.badRequest;
import static com.jujin.agent.web.support.ApiSupport.notFound;
import static com.jujin.agent.web.support.ApiSupport.pathVar;

/**
 * 站点配方（`web_fetch` 的 siteId）—— **用户配置**，由设置界面维护。
 *
 * <p>为什么是用户配置而不是 agent 自动生成：2026-11-10 实跑三个"看起来合理"的模板，
 * 两个返回 200 但内容是反爬页 / JS 空壳。机器判断题面不可靠，人一眼能看出来。
 *
 * <p>「试抓」与运行期 `web_fetch` 走**同一条路径**（{@link WebFetcher} +
 * {@link ContentQuality}），否则会出现"界面说没问题、实际抓不到"——
 * 两套判据必然漂移。
 */
public final class SiteHandlers {

    private SiteHandlers() {}

    // ── GET /api/sites ──────────────────────────────────────

    public static final class ListSites implements RouteHandler {
        private final SiteRegistry sites;

        public ListSites(@Inject SiteRegistry sites) { this.sites = sites; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            var out = new ArrayList<Map<String, Object>>();
            for (var e : sites.entries()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("id", e.spec().id());
                m.put("title", e.spec().title());
                m.put("url", e.spec().urlTemplate());
                m.put("params", e.spec().params());
                m.put("source", e.source() == SiteRegistry.Source.BUILTIN ? "builtin" : "user");
                out.add(m);
            }
            ctx.sendJson(200, Map.of("sites", out));
        }
    }

    // ── PUT /api/sites/{id} ─────────────────────────────────

    public static final class SaveSite implements RouteHandler {
        private final SiteRegistry sites;

        public SaveSite(@Inject SiteRegistry sites) { this.sites = sites; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            JsonObject body = readBody(ctx);
            var spec = specOf(id, body);
            try {
                sites.save(spec);
            } catch (IllegalArgumentException e) {
                throw badRequest(e.getMessage());
            } catch (IllegalStateException e) {
                throw new ApiException(500, e.getMessage());
            }
            ctx.sendJson(200, Map.of("id", spec.id(), "saved", true));
        }
    }

    // ── DELETE /api/sites/{id} ──────────────────────────────

    public static final class DeleteSite implements RouteHandler {
        private final SiteRegistry sites;

        public DeleteSite(@Inject SiteRegistry sites) { this.sites = sites; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            try {
                sites.remove(id);
            } catch (IllegalArgumentException e) {
                throw badRequest(e.getMessage());
            } catch (IllegalStateException e) {
                throw new ApiException(500, e.getMessage());
            }
            ctx.sendJson(200, Map.of("id", id, "deleted", true));
        }
    }

    // ── POST /api/sites/verify ──────────────────────────────

    /**
     * 试抓一次（不落盘）。
     *
     * <p>入参：{@code {"url": "...", "params": {...}}} —— 界面上的**草稿**：
     * 模板 + 一组示例参数。没填参数时按"模板本身就是完整 URL"处理。
     */
    public static final class VerifySite implements RouteHandler {
        private final WebFetcher fetcher;
        private final SiteRegistry sites;

        public VerifySite(@Inject WebFetcher fetcher, @Inject SiteRegistry sites) {
            this.fetcher = fetcher;
            this.sites = sites;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            JsonObject body = readBody(ctx);
            String id = body.getString("id");

            // 两种姿势：给 id（验证已保存的）+ 参数；或给草稿模板 + 参数
            String template = body.getString("url");
            JsonArray paramsArr = body.getArray("params");
            var declared = new LinkedHashSet<String>();
            if (paramsArr != null) for (int i = 0; i < paramsArr.size(); i++) declared.add(paramsArr.getString(i));

            Map<String, String> values = new LinkedHashMap<>();
            JsonObject valuesObj = body.getObject("values");
            if (valuesObj != null) {
                valuesObj.keySet().forEach(k -> values.put(k, valuesObj.getString(k)));
            }

            String url;
            if (id != null && !id.isBlank()) {
                var spec = sites.find(id).orElseThrow(() -> notFound("没有这个站点：" + id));
                template = spec.urlTemplate();
                declared = new LinkedHashSet<>(spec.params());
            }
            if (template == null || template.isBlank()) {
                throw badRequest("缺少 url（模板）或 id");
            }
            try {
                url = declared.isEmpty() ? template
                    : new SiteSpec("(draft)", "(draft)", template, declared).resolve(values);
            } catch (IllegalArgumentException e) {
                throw badRequest(e.getMessage());
            }

            // 与运行期同一条安全闸
            var verdict = SsrfGuard.check(url);
            if (!verdict.allowed()) {
                throw badRequest("地址被安全闸拒绝：" + verdict.reason());
            }
            try {
                var r = fetcher.fetch(url, Duration.ofSeconds(20));
                String suspect = ContentQuality.boilerplateReason(r.text());
                String text = r.text() == null ? "" : r.text();
                var out = new LinkedHashMap<String, Object>();
                out.put("url", r.url());
                out.put("status", r.status());
                out.put("title", r.title());
                out.put("chars", text.length());
                out.put("suspect", suspect);          // null = 看起来像正文
                out.put("ok", suspect == null && r.status() == 200);
                out.put("snippet", text.length() > 240 ? text.substring(0, 240) : text);
                ctx.sendJson(200, out);
            } catch (java.io.IOException e) {
                throw new ApiException(502, "抓取失败（网络/超时）：" + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException(502, "抓取被中断");
            }
        }
    }

    // ── helpers ─────────────────────────────────────────────

    private static JsonObject readBody(HttpExchange ctx) {
        String raw;
        try {
            byte[] bytes = ctx.body();
            raw = bytes == null ? null : new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw badRequest("读取请求体失败：" + e.getMessage());
        }
        if (raw == null || raw.isBlank()) throw badRequest("请求体为空（需要 JSON）");
        try {
            JsonObject o = JsonUtils.parseObject(raw);
            if (o == null) throw badRequest("请求体不是 JSON 对象");
            return o;
        } catch (RuntimeException e) {
            throw badRequest("请求体不是合法 JSON：" + e.getMessage());
        }
    }

    private static SiteSpec specOf(String id, JsonObject body) {
        String url = body.getString("url");
        if (url == null || url.isBlank()) throw badRequest("缺少 url（站点模板）");
        String title = body.getString("title");
        JsonArray params = body.getArray("params");
        var set = new LinkedHashSet<String>();
        if (params != null) for (int i = 0; i < params.size(); i++) set.add(params.getString(i));
        try {
            return new SiteSpec(id, title == null || title.isBlank() ? id : title, url, set);
        } catch (IllegalArgumentException e) {
            throw badRequest(e.getMessage());
        }
    }
}
