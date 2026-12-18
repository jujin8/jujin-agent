package com.jujin.agent.http.handler;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.local.storage.db.FileRunStore;
import com.jujin.agent.storage.model.PlaybookEntry;
import com.jujin.agent.local.http.openapi.ApiContracts;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.local.http.openapi.Schema;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * schema 与真实 handler 响应的一致性抽样。
 *
 * <p>契约不是"写一份好看的 JSON"：这里直接调用 handler，拿真实 JSON 反向校验
 * required/类型/数组元素。RunView / ChatAccepted / BatchStatus 是三种典型形状，
 * 覆盖"全字段"、"可选字段"、"列表嵌套"三种情况。
 */
class ApiSchemaConformanceTest {

    private static final class FakeCtx {
        final String pathValue;
        final Map<String, String> query;
        final Map<String, String> headers = new java.util.LinkedHashMap<>();
        Integer status;
        String json;

        FakeCtx(String pathValue) { this(pathValue, Map.of()); }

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
                    case "setHeader" -> {
                        headers.put((String) a[0], (String) a[1]);
                        yield null;
                    }
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    @Test
    void runViewMatchesActualGetRunResponse(@TempDir Path home) throws Exception {
        var runs = new FileRunStore(home);
        var run = runs.create("diagnosis.full", "acc-a", "测试 run");
        var ctx = new FakeCtx(run.id().value());

        RequestContext.run(RequestAccount.local("acc-a"), () -> {
            try {
                new RunHandlers.GetRun(runs, new RequestAccounts(null)).handle(ctx.proxy());
            } catch (Exception e) { throw new RuntimeException(e); }
        });

        assertEquals(200, ctx.status);
        validate("RunView", JsonUtils.parseObject(ctx.json).toMap());
    }

    @Test
    void chatAcceptedMatchesActualResponseBody() {
        var body = ChatHandlers.acceptedBody("queued(2)", "s1", "/api/sessions/");
        validate("ChatAccepted", body);
        var plain = ChatHandlers.acceptedBody(null, "s1", "/api/sessions/");
        validate("ChatAccepted", plain);
    }

    @Test
    void batchStatusMatchesActualResponse(@TempDir Path home) throws Exception {
        var service = new BatchScoringService(new com.jujin.agent.local.adapters.quant.FileBatchScoreRepository(home), null, null, List.of());
        var ctx = new FakeCtx(null);
        new AnalysisBatchRunHandlers.BatchStatus(service).handle(ctx.proxy());

        assertEquals(200, ctx.status);
        validate("BatchStatus", JsonUtils.parseObject(ctx.json).toMap());
    }

    @Test
    void commandListMatchesActualResponse() throws Exception {
        var descriptor = new com.jujin.agent.runtime.command.CommandDescriptor(
            "ledger_backfill", "回填", "测试命令", "",
            java.util.Map.of("type", "object"),
            com.jujin.agent.runtime.core.Sensitivity.WRITE,
            com.jujin.agent.runtime.core.CostTier.FREE, true);
        var bus = new com.jujin.agent.command.SimpleCommandBus().register(descriptor,
            (c, a) -> com.jujin.agent.runtime.command.CommandResult.ok(java.util.Map.of(), "ok"));
        var ctx = new FakeCtx(null);
        new CommandHandlers.ListCommands(bus).handle(ctx.proxy());

        assertEquals(200, ctx.status);
        validate("CommandList", JsonUtils.parseObject(ctx.json).toMap());
    }

    @Test
    void playbookListMatchesActualResponse(@TempDir Path home) throws Exception {
        var ctx = new FakeCtx(null);
        RequestContext.run(RequestAccount.local("acc-a"), () -> {
            try {
                new PlaybookHandlers.ListEntries(new FakePlaybook(), new RequestAccounts(null))
                    .handle(ctx.proxy());
            } catch (Exception e) { throw new RuntimeException(e); }
        });

        assertEquals(200, ctx.status);
        var body = JsonUtils.parseObject(ctx.json).toMap();
        validate("PlaybookList", body);
        // null 就是"没有这个数"，不能被 0 / -1 之类的哨兵替代
        var first = (java.util.Map<?, ?>) ((java.util.List<?>) body.get("entries")).get(0);
        assertTrue(first.containsKey("avgRet"), first.toString());
        assertNull(first.get("avgRet"), first.toString());
    }

    @Test
    void marketQuoteMatchesActualResponse() {
        var q = com.jujin.agent.market.model.GlobalQuote
            .builder(com.jujin.agent.storage.StockIdentity.of("AAPL", com.jujin.agent.storage.Market.US))
            .name("Apple")
            .curPrice(new java.math.BigDecimal("190.12"))
            .lastClose(new java.math.BigDecimal("188.00"))
            .volume(0)   // 无成交 → 契约里应是 null，不是 0
            .source("yahoo")
            .build();

        var body = JsonUtils.parseObject(
            JsonUtils.toJson(MarketQuoteHandlers.toView(q))).toMap();
        validate("MarketQuote", body);
        assertNull(body.get("volume"), "无成交的 volume 必须是 null");
        assertNotNull(body.get("changePct"), "涨跌幅由 curPrice/lastClose 计算");
    }

    @Test
    void klineBarMatchesActualResponse() {
        com.jujin.agent.storage.KLineBar bar = new com.jujin.agent.storage.KLineBar() {
            @Override public java.time.LocalDate date() { return java.time.LocalDate.of(2026, 11, 19); }
            @Override public java.math.BigDecimal open() { return java.math.BigDecimal.ONE; }
            @Override public java.math.BigDecimal high() { return java.math.BigDecimal.TEN; }
            @Override public java.math.BigDecimal low() { return java.math.BigDecimal.ZERO; }
            @Override public java.math.BigDecimal close() { return java.math.BigDecimal.ONE; }
            @Override public long volume() { return 1000; }
        };

        var body = JsonUtils.parseObject(JsonUtils.toJson(
            MarketQuoteHandlers.toBarList(List.of(bar)).get(0))).toMap();
        validate("KlineBar", body);
        assertEquals("2026-11-19", body.get("date"), "K 线日期是 ISO 字符串");
    }

    @Test
    void dataFeedInfoMatchesActualResponse() throws Exception {
        var feed = new com.jujin.agent.market.source.MarketDataFeed(List.of());
        try {
            var ctx = new FakeCtx(null);
            new SystemHandlers.DataFeedInfo(feed).handle(ctx.proxy());

            assertEquals(200, ctx.status);
            validate("DataFeedInfo", JsonUtils.parseObject(ctx.json).toMap());
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSourcesLedgerMatchesActualResponse() throws Exception {
        var feed = new com.jujin.agent.market.source.MarketDataFeed(List.of(
            new LedgerAdapter("quote-a", java.util.Set.of(DataTopic.QUOTE),
                java.util.Set.of(Market.CN),
                new SourceDescriptor("provider-a", SourceDescriptor.Mode.LIVE,
                    SourceDescriptor.AsOfMode.STORAGE, SourceDescriptor.CostTier.FREE_TIER,
                    null, "免费额度源")),
            new LedgerAdapter("fin-paid", java.util.Set.of(DataTopic.FINANCIALS),
                java.util.Set.of(Market.US),
                new SourceDescriptor("provider-b", SourceDescriptor.Mode.LIVE,
                    SourceDescriptor.AsOfMode.NONE, SourceDescriptor.CostTier.PAID,
                    "INFOWAY_API_KEY", "付费源"))));
        try {
            var ctx = new FakeCtx(null);
            new SystemHandlers.DataSources(feed).handle(ctx.proxy());

            assertEquals(200, ctx.status);
            var body = JsonUtils.parseObject(ctx.json).toMap();
            validate("DataSourceLedger", body);

            var sources = (java.util.List<?>) body.get("sources");
            assertEquals(2, sources.size(), "按注册顺序返回，不因过滤缺失");
            assertEquals(java.util.List.of("quality", "speed", "cost", "local_first"),
                body.get("profiles"));

            var first = (java.util.Map<?, ?>) sources.get(0);
            assertEquals("quote-a", first.get("id"));
            assertEquals(0, first.get("registrationOrder"));
            assertEquals("FREE_TIER", first.get("costTier"));
            assertEquals("STORAGE", first.get("asOf"));
            assertEquals("no-store", ctx.headers.get("Cache-Control"));

            assertEquals(0, LedgerAdapter.fetchCalls, "台账端点不能触发任何 adapter fetch");
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSourcesLedgerFiltersByTopicAndMarket() throws Exception {
        var feed = new com.jujin.agent.market.source.MarketDataFeed(List.of(
            new LedgerAdapter("quote-a", java.util.Set.of(DataTopic.QUOTE),
                java.util.Set.of(Market.CN),
                new SourceDescriptor("provider-a", SourceDescriptor.Mode.LIVE,
                    SourceDescriptor.AsOfMode.NONE, null, "")),
            new LedgerAdapter("fin-paid", java.util.Set.of(DataTopic.FINANCIALS),
                java.util.Set.of(Market.US),
                new SourceDescriptor("provider-b", SourceDescriptor.Mode.LIVE,
                    SourceDescriptor.AsOfMode.NONE, null, ""))));
        try {
            var byTopic = new FakeCtx(null, java.util.Map.of("topic", "QUOTE"));
            new SystemHandlers.DataSources(feed).handle(byTopic.proxy());
            assertEquals(200, byTopic.status);
            assertEquals(1, ((java.util.List<?>) JsonUtils.parseObject(byTopic.json)
                .toMap().get("sources")).size());

            var byMarket = new FakeCtx(null, java.util.Map.of("market", "us"));
            new SystemHandlers.DataSources(feed).handle(byMarket.proxy());
            assertEquals(200, byMarket.status);
            var mSources = (java.util.List<?>) JsonUtils.parseObject(byMarket.json)
                .toMap().get("sources");
            assertEquals(1, mSources.size());
            assertEquals("fin-paid", ((java.util.Map<?, ?>) mSources.get(0)).get("id"));

            var empty = new FakeCtx(null, java.util.Map.of("topic", "MARGIN"));
            new SystemHandlers.DataSources(feed).handle(empty.proxy());
            assertEquals(200, empty.status, "空结果仍是 200");
            assertEquals(0, ((java.util.List<?>) JsonUtils.parseObject(empty.json)
                .toMap().get("sources")).size());

            var badTopic = new FakeCtx(null, java.util.Map.of("topic", "NOPE"));
            var ex = assertThrows(com.jujin.agent.http.support.ApiException.class,
                () -> new SystemHandlers.DataSources(feed).handle(badTopic.proxy()));
            assertEquals(400, ex.status());
            assertTrue(ex.getMessage().contains("QUOTE"), ex.getMessage());

            var badMarket = new FakeCtx(null, java.util.Map.of("market", "JP"));
            var ex2 = assertThrows(com.jujin.agent.http.support.ApiException.class,
                () -> new SystemHandlers.DataSources(feed).handle(badMarket.proxy()));
            assertEquals(400, ex2.status());
        } finally {
            feed.close();
        }
    }

    /** 最小台账适配器：只提供元数据，fetch 一次都不应发生。 */
    private static final class LedgerAdapter
            implements com.jujin.agent.market.spi.SourceAdapter {
        static int fetchCalls;
        private final String name;
        private final java.util.Set<DataTopic> topics;
        private final java.util.Set<Market> markets;
        private final SourceDescriptor descriptor;

        LedgerAdapter(String name, java.util.Set<DataTopic> topics,
                      java.util.Set<Market> markets, SourceDescriptor descriptor) {
            this.name = name;
            this.topics = topics;
            this.markets = markets;
            this.descriptor = descriptor;
        }

        @Override public String name() { return name; }
        @Override public java.util.Set<DataTopic> topics() { return topics; }
        @Override public java.util.Set<Market> markets() { return markets; }
        @Override public SourceDescriptor descriptor() { return descriptor; }
        @Override public java.util.List<com.jujin.agent.storage.model.DataItem> fetch(
                DataTopic topic, String code, Market market) {
            fetchCalls++;
            return java.util.List.of();
        }
    }

    @Test
    void siteListMatchesActualResponse() throws Exception {
        var registry = new com.jujin.agent.content.search.SiteRegistry(java.util.Map.of(
            "demo", new com.jujin.agent.content.search.SiteSpec(
                "demo", "演示", "https://example.com/{q}", java.util.Set.of("q"))));
        var ctx = new FakeCtx(null);
        new SiteHandlers.ListSites(registry).handle(ctx.proxy());

        assertEquals(200, ctx.status);
        var body = JsonUtils.parseObject(ctx.json).toMap();
        validate("SiteList", body);
        var site = (java.util.Map<?, ?>) ((java.util.List<?>) body.get("sites")).get(0);
        assertEquals("user", site.get("source"), "非内置 id 的来源是 user");
    }

    @Test
    void roleListMatchesActualResponse() throws Exception {
        var ctx = new FakeCtx(null);
        new RoleHandlers.ListRoles().handle(ctx.proxy());

        assertEquals(200, ctx.status);
        validate("RoleList", JsonUtils.parseObject(ctx.json).toMap());
    }

    @Test
    void memoryDetailMatchesActualResponse(@TempDir Path home) throws Exception {
        var dir = home.resolve(com.jujin.agent.config.StoragePaths.accountDiagnosisMemory("acc-a"));
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.writeString(dir.resolve("600519_value.json"), """
            {"v":1,"ticker":"600519","investStyle":"value","market":"CN",
             "date":"2026-01-05","decision":"BUY","confidence":80,"position":30,
             "reasoning":"估值低","pending":false,"rawReturn":"+1.0%","alphaReturn":"-2.0%",
             "holdingDays":"40d","reflection":"对","importance":9,"expiresAt":""}
            """);
        var memories = new com.jujin.agent.assess.store.DiagnosisMemories(
            new com.jujin.agent.local.adapters.assess.FileDiagnosisMemoryStore(
                home, java.time.Clock.systemUTC()), 50, java.time.Clock.systemUTC());
        var ctx = new FakeCtx("600519");

        RequestContext.run(RequestAccount.local("acc-a"), () -> {
            try {
                new AnalysisMemoryHandlers.MemoryGet(memories, new RequestAccounts(null))
                    .handle(ctx.proxy());
            } catch (Exception e) { throw new RuntimeException(e); }
        });

        assertEquals(200, ctx.status);
        validate("MemoryDetail", JsonUtils.parseObject(ctx.json).toMap());
    }

    /** 心法读端口的最小假件：只有列表需要的那两条记录。 */
    private static final class FakePlaybook
            implements com.jujin.agent.storage.port.PlaybookLifecyclePort {
        private final PlaybookEntry entry = new PlaybookEntry("pb-1", "technical", "CN",
            "BULLISH", "RSI 低位反转", "RSI<30 且放量 → 次日买入",
            12, 8, null, "", "candidate", 1, "", null, null,
            com.jujin.agent.storage.MarketTime.now(), null, null);

        @Override public boolean createCandidate(String a, PlaybookEntry e) { return true; }
        @Override public void recordVerification(String a, String id, boolean pass, String note,
                                                 Integer s, Double r) { }
        @Override public boolean activate(String a, String id) { return false; }
        @Override public boolean retire(String a, String id, String reason) { return false; }
        @Override public PlaybookEntry get(String a, String id) { return entry; }
        @Override public List<PlaybookEntry> list(String a, String status) { return List.of(entry); }
    }

    // ── 最小 JSON Schema 校验器 ─────────────────────────────

    private static void validate(String component, Object value) {
        validate(schema(component), value, component);
    }

    private static Schema schema(String name) {
        var s = ApiContracts.components().get(name);
        assertNotNull(s, "components 缺少 schema: " + name);
        return s;
    }

    private static void validate(Schema schema, Object value, String path) {
        switch (schema) {
            case Schema.Ref r -> validate(schema(r.name()), value, path);
            case Schema.Nullable n -> {
                if (value != null) validate(n.inner(), value, path);
            }
            case Schema.Value v -> {
                switch (v.type()) {
                    case "string" -> assertTrue(value instanceof String,
                        path + " 必须是 string，实际 " + typeOf(value));
                    case "integer" -> assertTrue(value instanceof Number
                            && ((Number) value).doubleValue() == Math.rint(((Number) value).doubleValue()),
                        path + " 必须是 integer，实际 " + value);
                    case "number" -> assertTrue(value instanceof Number,
                        path + " 必须是 number，实际 " + typeOf(value));
                    case "boolean" -> assertTrue(value instanceof Boolean,
                        path + " 必须是 boolean，实际 " + typeOf(value));
                    default -> { }
                }
                if (!v.enumValues().isEmpty()) {
                    assertTrue(v.enumValues().contains(String.valueOf(value)),
                        path + " 必须是枚举 " + v.enumValues() + "，实际 " + value);
                }
            }
            case Schema.ArrayOf a -> {
                assertTrue(value instanceof List, path + " 必须是数组，实际 " + typeOf(value));
                int i = 0;
                for (Object item : (List<?>) value) validate(a.items(), item, path + "[" + i++ + "]");
            }
            case Schema.ObjectOf o -> {
                assertTrue(value instanceof Map, path + " 必须是对象，实际 " + typeOf(value));
                var map = (Map<?, ?>) value;
                for (String required : o.required()) {
                    assertTrue(map.containsKey(required), path + " 缺少必填字段 " + required);
                }
                for (var e : o.properties().entrySet()) {
                    if (map.containsKey(e.getKey())) {
                        validate(e.getValue(), map.get(e.getKey()), path + "." + e.getKey());
                    }
                }
            }
            case Schema.MapOf d -> {
                assertTrue(value instanceof Map, path + " 必须是对象，实际 " + typeOf(value));
                for (var e : ((Map<?, ?>) value).entrySet()) {
                    validate(d.values(), e.getValue(), path + "." + e.getKey());
                }
            }
            case Schema.Freeform ignored -> { }
            case Schema.Any ignored -> { }
        }
    }

    private static String typeOf(Object value) {
        return value == null ? "null" : value.getClass().getSimpleName();
    }
}
