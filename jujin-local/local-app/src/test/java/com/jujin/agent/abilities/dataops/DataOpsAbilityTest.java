package com.jujin.agent.abilities.dataops;

import com.jujin.agent.abilities.support.dataops.DataCoverage;
import com.jujin.agent.abilities.support.dataops.DataRefreshService;
import com.jujin.agent.abilities.support.dataops.DataUpdateStatus;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.source.SourceRouteProfile;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.local.storage.maintenance.FactorArchiveMaintenance;
import com.jujin.agent.local.storage.db.DataL0Check;
import com.jujin.agent.local.storage.db.PublicDatabases;
import com.jujin.agent.local.storage.db.QuoteBars;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.port.DataCoveragePort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** 批量工具的 status 透传 + data_sources 只读台账。 */
class DataOpsAbilityTest {

    private static final class Fake extends DataRefreshService {
        SourceRouteProfile lastProfile;
        String lastKind;
        String lastSource;
        boolean called;
        Fake() { super(null, null); }

        @Override public ToolResult refreshResult(String kind, List<String> codes, int maxAgeDays,
                                                  SourceRouteProfile profile, String source) {
            this.called = true;
            this.lastKind = kind;
            this.lastProfile = profile;
            this.lastSource = source;
            return ToolResult.counts("合计 2 成功 / 1 失败", 2, 1);
        }

        @Override public ToolResult recomputeFactorsResult(String from, String to) {
            return ToolResult.counts("1 个因子被跳过", 2, 1);
        }
    }

    /** 只提供元数据的适配器；台账不允许调用 fetch，所以调用次数必须一直是 0。 */
    private static final class StubAdapter implements SourceAdapter {
        private final String name;
        private final Set<DataTopic> topics;
        private final Set<Market> markets;
        private final SourceDescriptor descriptor;
        private final String error;
        private boolean enabled = true;
        int fetchCalls;

        StubAdapter(String name, Set<DataTopic> topics, Set<Market> markets,
                    SourceDescriptor descriptor) {
            this(name, topics, markets, descriptor, null);
        }

        StubAdapter(String name, Set<DataTopic> topics, Set<Market> markets,
                    SourceDescriptor descriptor, String error) {
            this.name = name;
            this.topics = topics;
            this.markets = markets;
            this.descriptor = descriptor;
            this.error = error;
        }

        @Override public String name() { return name; }
        @Override public Set<DataTopic> topics() { return topics; }
        @Override public Set<Market> markets() { return markets; }
        @Override public SourceDescriptor descriptor() { return descriptor; }
        @Override public boolean isEnabled() { return enabled; }

        @Override
        public List<DataItem> fetch(DataTopic topic, String code, Market market) {
            fetchCalls++;
            if (error != null) throw new IllegalStateException(error);
            return List.of();
        }
    }

    private static MarketDataFeed feed(StubAdapter... adapters) {
        return new MarketDataFeed(List.<SourceAdapter>of(adapters));
    }

    private static MarketDataFeed sampleFeed() {
        return feed(
            new StubAdapter("live-quote", Set.of(DataTopic.QUOTE), Set.of(Market.CN),
                new SourceDescriptor("tencent-quote", SourceDescriptor.Mode.LIVE, SourceDescriptor.AsOfMode.NONE,
                    null, "实时行情")),
            new StubAdapter("local-kline", Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
                new SourceDescriptor("db-kline", SourceDescriptor.Mode.LOCAL_CACHE, SourceDescriptor.AsOfMode.STORAGE,
                    null, "本地 K 线")),
            new StubAdapter("us-fin", Set.of(DataTopic.FINANCIALS), Set.of(Market.US, Market.HK),
                new SourceDescriptor("infoway-fundamentals", SourceDescriptor.Mode.LIVE, SourceDescriptor.AsOfMode.NONE,
                    "INFOWAY_API_KEY", "")));
    }

    private static Map<String, Tool> tools(MarketDataFeed feed) {
        return new DataOpsAbility(new Fake(), null, null, feed)
            .toolsFor(AbilityContext.local("CN")).stream()
            .collect(Collectors.toMap(Tool::name, Function.identity()));
    }

    private static ToolResult sourcesOf(MarketDataFeed feed, Map<String, Object> args) throws Exception {
        return tools(feed).get("data_sources").invoke(args);
    }

    @Test
    void archiveToolDefaultsToDryRunAndPassesArgs() throws Exception {
        var calls = new ArrayList<String>();
        var maint = new FactorArchiveMaintenance(null, null, Path.of("."), Path.of("."),
            () -> false, p -> Long.MAX_VALUE, (a, b, c, d, e, f) -> null,
            () -> 2026, Duration.ZERO) {
            @Override
            public Report maintain(boolean dryRun, Integer keepYearsOverride, boolean precomputeRunning) {
                calls.add(dryRun + "/" + keepYearsOverride + "/" + precomputeRunning);
                return new Report(Outcome.DRY_RUN, dryRun,
                    keepYearsOverride == null ? 2 : keepYearsOverride,
                    List.of(), List.of(), List.of(), 0, 0, 0, "dry_run 示例");
            }
        };
        var ability = new DataOpsAbility(new Fake(), null, null, null, maint);
        var tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("archive_factor")).findFirst().orElseThrow();

        assertEquals(Sensitivity.WRITE, tool.sensitivity(), "归档是写操作（HITL 会确认）");
        assertEquals(ToolStatus.OK, tool.invoke(Map.of()).status(), "默认 dry_run");
        assertEquals(ToolStatus.OK,
            tool.invoke(Map.of("dry_run", false, "keep_years", 3)).status());
        assertEquals(List.of("true/null/false", "false/3/false"), calls,
            "默认 dry_run=true；参数按原样传给维护服务");
    }

    @Test
    void archiveToolFailsWhenServiceMissing() throws Exception {
        var r = toolWith(new Fake(), "archive_factor").invoke(Map.of());
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("未注入"), r.text());
    }

    private static Tool toolWith(Fake fake, String name) {
        return new DataOpsAbility(fake, null, null, null)
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void refreshPartialIsPropagated() throws Exception {
        var r = tools(null).get("refresh_data").invoke(Map.of("kind", "quote"));
        assertEquals(ToolStatus.PARTIAL, r.status());
        assertEquals(2, r.succeeded());
        assertEquals(1, r.failed());
    }

    @Test
    void recomputePartialIsPropagated() throws Exception {
        var r = tools(null).get("recompute_factors").invoke(Map.of());
        assertEquals(ToolStatus.PARTIAL, r.status());
        assertEquals(2, r.succeeded());
        assertEquals(1, r.failed());
    }

    @Test
    void refreshDefaultsToQualityProfile() throws Exception {
        var fake = new Fake();
        var r = toolWith(fake, "refresh_data").invoke(Map.of("kind", "quote"));
        assertEquals(ToolStatus.PARTIAL, r.status());
        assertEquals("quote", fake.lastKind);
        assertEquals(SourceRouteProfile.QUALITY, fake.lastProfile, "未传 profile 时默认 quality");
    }

    @Test
    void refreshPassesExplicitProfile() throws Exception {
        var fake = new Fake();
        toolWith(fake, "refresh_data").invoke(Map.of("kind", "quote", "profile", "SPEED"));
        assertEquals(SourceRouteProfile.SPEED, fake.lastProfile, "profile 大小写不敏感并透传");

        toolWith(fake, "refresh_data").invoke(Map.of("kind", "quote", "profile", "local_first"));
        assertEquals(SourceRouteProfile.LOCAL_FIRST, fake.lastProfile);
    }

    @Test
    void refreshPassesSourceOverride() throws Exception {
        var fake = new Fake();
        var r = toolWith(fake, "refresh_data")
            .invoke(Map.of("kind", "quote", "source", "tencent-fq-kline"));
        assertEquals(ToolStatus.PARTIAL, r.status());
        assertEquals("tencent-fq-kline", fake.lastSource);
        assertNull(fake.lastProfile, "只给 source 时不应声称 profile 参与");

        toolWith(fake, "refresh_data")
            .invoke(Map.of("kind", "quote", "source", "tencent-fq-kline", "profile", "speed"));
        assertEquals("tencent-fq-kline", fake.lastSource);
        assertEquals(SourceRouteProfile.SPEED, fake.lastProfile, "source 与 profile 同时传：都透传，服务层 source 优先");
    }

    @Test
    void sourceSkipsInvalidProfileParsing() throws Exception {
        var fake = new Fake();
        var r = toolWith(fake, "refresh_data").invoke(Map.of(
            "kind", "quote", "source", "tencent-fq-kline", "profile", "fastest"));

        assertEquals(ToolStatus.PARTIAL, r.status(), "source 优先，非法 profile 不应报错");
        assertEquals("tencent-fq-kline", fake.lastSource);
        assertNull(fake.lastProfile, "source 覆盖时 profile 不参与路由");
        assertTrue(fake.called);
    }

    @Test
    void refreshWithoutSourcePassesNull() throws Exception {
        var fake = new Fake();
        toolWith(fake, "refresh_data").invoke(Map.of("kind", "quote"));
        assertNull(fake.lastSource);
        assertTrue(fake.called);
    }

    @Test
    void refreshRejectsUnknownProfile() throws Exception {
        var fake = new Fake();
        var r = toolWith(fake, "refresh_data")
            .invoke(Map.of("kind", "quote", "profile", "fastest"));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("允许值"), r.text());
        assertTrue(r.text().contains("quality"), r.text());
        assertNull(fake.lastProfile, "非法 profile 不应触达刷新逻辑");
        assertFalse(fake.called, "非法 profile 不应调用刷新服务");
    }

    @Test
    void dataSources_listsAllSourcesInRegistrationOrder() throws Exception {
        var feed = sampleFeed();
        try {
            var r = sourcesOf(feed, Map.of());
            assertEquals(ToolStatus.OK, r.status());
            String text = r.text();
            assertTrue(text.contains("[01] id=live-quote"), text);
            assertTrue(text.contains("[02] id=local-kline"), text);
            assertTrue(text.contains("[03] id=us-fin"), text);
            assertTrue(text.contains("mode=LIVE"), text);
            assertTrue(text.contains("mode=LOCAL_CACHE"), text);
            assertTrue(text.contains("cost=FREE"), text);
            assertTrue(text.contains("writeBack=-"), text);
            assertTrue(text.contains("asOf=STORAGE"), text);
            assertTrue(text.contains("asOf=NONE"), text);
            assertTrue(text.contains("available=true"), text);
            assertTrue(text.contains("circuitOpen=false"), text);
            assertTrue(text.contains("routing=true"), text);
            assertTrue(text.contains("briefError=-"), text);
            assertTrue(text.contains("authEnv=INFOWAY_API_KEY"), text);
            assertTrue(text.contains("consecutiveFailures=0"), text);
            assertTrue(text.contains("lastSuccess=-"), text);
            assertTrue(text.contains("lastLatencyMs=-"), text);
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_filtersByTopic() throws Exception {
        var feed = sampleFeed();
        try {
            String text = sourcesOf(feed, Map.of("topic", "QUOTE")).text();
            assertTrue(text.contains("id=live-quote"), text);
            assertFalse(text.contains("id=local-kline"), text);
            assertFalse(text.contains("id=us-fin"), text);
            assertTrue(text.contains("共 1 个"), text);
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_filtersByMarket() throws Exception {
        var feed = sampleFeed();
        try {
            String text = sourcesOf(feed, Map.of("market", "US")).text();
            assertTrue(text.contains("id=us-fin"), text);
            assertFalse(text.contains("id=live-quote"), text);
            assertTrue(text.contains("共 1 个"), text);
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_rejectsUnknownTopicAndMarket() throws Exception {
        var feed = sampleFeed();
        try {
            var badTopic = sourcesOf(feed, Map.of("topic", "NOT_A_TOPIC"));
            assertEquals(ToolStatus.FAILED, badTopic.status());
            assertTrue(badTopic.text().contains("允许值"), badTopic.text());
            assertTrue(badTopic.text().contains("QUOTE"), badTopic.text());

            var badMarket = sourcesOf(feed, Map.of("market", "JP"));
            assertEquals(ToolStatus.FAILED, badMarket.status());
            assertTrue(badMarket.text().contains("CN, US, HK"), badMarket.text());
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_emptyMatchIsOkWithExplicitMessage() throws Exception {
        var feed = sampleFeed();
        try {
            var r = sourcesOf(feed, Map.of("topic", "MARGIN"));
            // 仓库约定：空结果不是失败（docs/tool-result-status.md）
            assertEquals(ToolStatus.OK, r.status());
            assertTrue(r.text().contains("没有匹配的数据源"), r.text());
            assertTrue(r.text().contains("topic=MARGIN"), r.text());
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_showsAvailabilitySeparatelyFromCircuit() throws Exception {
        var noKey = new StubAdapter("no-key", Set.of(DataTopic.FINANCIALS), Set.of(Market.CN),
            new SourceDescriptor("infoway-fundamentals", SourceDescriptor.Mode.LIVE,
                SourceDescriptor.AsOfMode.NONE, "INFOWAY_API_KEY", "未配置 key 时自动禁用"));
        noKey.enabled = false;
        var feed = feed(noKey);
        try {
            var r = sourcesOf(feed, Map.of());
            assertEquals(ToolStatus.OK, r.status());
            String text = r.text();
            assertTrue(text.contains("id=no-key"), text);
            assertTrue(text.contains("available=false"), text);
            assertTrue(text.contains("circuitOpen=false"), text);
            assertTrue(text.contains("routing=false"), text);
            assertFalse(text.contains("enabled="), "工具不再输出模糊的 enabled 字段");
            assertEquals(0, noKey.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_briefsAndRedactsLongMultilineErrors() throws Exception {
        String longTail = "x".repeat(400);
        var broken = new StubAdapter("broken", Set.of(DataTopic.QUOTE), Set.of(Market.CN),
            new SourceDescriptor("broken", SourceDescriptor.Mode.LIVE,
                SourceDescriptor.AsOfMode.NONE, null, ""),
            "line1\nline2 token=secret123 " + longTail);
        var feed = feed(broken);
        try {
            // 触发一次失败，让 MarketDataFeed 记录 lastError
            feed.fetch(DataTopic.QUOTE, "600519", Market.CN);

            var r = sourcesOf(feed, Map.of());
            assertEquals(ToolStatus.OK, r.status());
            String line = r.text().lines()
                .filter(l -> l.contains("id=broken"))
                .findFirst().orElseThrow();
            String brief = line.substring(line.indexOf("briefError=") + "briefError=".length());
            brief = brief.substring(0, brief.indexOf(" authEnv="));

            assertTrue(brief.startsWith("line1 line2 token=***"), brief);
            assertFalse(brief.contains("secret123"), "凭证值不能出现在工具输出里");
            assertFalse(brief.contains("\n"), "briefError 必须是单行");
            assertTrue(brief.length() <= 160, "briefError 超长: " + brief.length());
            assertTrue(brief.endsWith("..."), "超长错误应截断");
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_redactsBearerJsonAndUserinfoSecrets() throws Exception {
        var broken = new StubAdapter("broken", Set.of(DataTopic.QUOTE), Set.of(Market.CN),
            new SourceDescriptor("broken", SourceDescriptor.Mode.LIVE,
                SourceDescriptor.AsOfMode.NONE, null, ""),
            "HTTP 401 Authorization: Bearer abc.def.ghi; "
                + "body={\"apiKey\":\"sk-123\",\"token\":\"t-456\"}; "
                + "from https://user:pass@api.example.com/x?password=pw&sig=sss");
        var feed = feed(broken);
        try {
            feed.fetch(DataTopic.QUOTE, "600519", Market.CN);

            String text = sourcesOf(feed, Map.of()).text();
            assertTrue(text.contains("Authorization: Bearer ***"), text);
            assertTrue(text.contains("\"apiKey\":\"***\""), text);
            assertTrue(text.contains("\"token\":\"***\""), text);
            assertTrue(text.contains("https://***@api.example.com"), text);
            assertTrue(text.contains("password=***"), text);
            assertTrue(text.contains("sig=***"), text);
            assertFalse(text.contains("abc.def.ghi"), text);
            assertFalse(text.contains("sk-123"), text);
            assertFalse(text.contains("t-456"), text);
            assertFalse(text.contains("user:pass"), text);
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_neverFetchesUpstream() throws Exception {
        var quote = new StubAdapter("live-quote", Set.of(DataTopic.QUOTE), Set.of(Market.CN),
            new SourceDescriptor("tencent-quote", SourceDescriptor.Mode.LIVE, SourceDescriptor.AsOfMode.NONE, null, ""));
        var kline = new StubAdapter("local-kline", Set.of(DataTopic.KLINE_DAILY), Set.of(Market.CN),
            new SourceDescriptor("db-kline", SourceDescriptor.Mode.LOCAL_CACHE, SourceDescriptor.AsOfMode.STORAGE, null, ""));
        var feed = feed(quote, kline);
        try {
            sourcesOf(feed, Map.of());
            sourcesOf(feed, Map.of("topic", "QUOTE", "market", "CN"));
            assertEquals(0, quote.fetchCalls);
            assertEquals(0, kline.fetchCalls);
        } finally {
            feed.close();
        }
    }

    @Test
    void dataSources_withoutFeedReturnsReadableFailure() throws Exception {
        var r = sourcesOf(null, Map.of());
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.text().contains("MarketDataFeed 未注入"), r.text());
    }

    // ── data_quality_check ──────────────────────────────────

    private static com.jujin.freeway.ioc.symbol.SymbolSource symbols() {
        return new com.jujin.freeway.ioc.symbol.SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public <T> T resolve(com.jujin.freeway.ioc.symbol.SymbolSpec<T> spec) {
                return spec.defaultValue();
            }
            @Override public String expand(String input) { return input; }
        };
    }

    private static KlineStore.Bar bar(double o, double h, double l, double c, long v, double amt) {
        return new KlineStore.Bar(LocalDate.of(2026, 11, 5),
            BigDecimal.valueOf(o), BigDecimal.valueOf(h), BigDecimal.valueOf(l),
            BigDecimal.valueOf(c), v, BigDecimal.valueOf(amt));
    }

    @Test
    void dataQualityCleanDataPasses(@TempDir Path dir) throws Exception {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        new QuoteBars(dbs).upsert(List.of(bar(10, 10, 9, 10, 100L, 9.5)),
            "600519", Market.CN, "D", false);

        var ability = new DataOpsAbility(new Fake(), null, null, null, null, new DataL0Check(dbs));
        var tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("data_quality_check")).findFirst().orElseThrow();

        var r = tool.invoke(Map.of());
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("全部通过"), r.text());
        assertTrue(r.text().contains("违规合计：0"), r.text());
        assertEquals(Sensitivity.READ, tool.sensitivity());
    }

    @Test
    void dataQualityViolationsAreReportedPerRule(@TempDir Path dir) throws Exception {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        // low=11 > close=10：破坏 OHLC 关系
        new QuoteBars(dbs).upsert(List.of(bar(10, 12, 11, 10, 100L, 10.0)),
            "600519", Market.CN, "D", false);

        var ability = new DataOpsAbility(new Fake(), null, null, null, null, new DataL0Check(dbs));
        var tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("data_quality_check")).findFirst().orElseThrow();

        var r = tool.invoke(Map.of());
        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("行情: OHLC 关系：1（违规）"), r.text());
        assertTrue(r.text().contains("违规合计：1"), r.text());
        assertFalse(r.text().contains("全部通过"), r.text());
    }

    @Test
    void dataQualityMissingServiceFails() throws Exception {
        var ability = new DataOpsAbility(new Fake(), null, null, null);
        var tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("data_quality_check")).findFirst().orElseThrow();

        var r = tool.invoke(Map.of());
        assertEquals(ToolStatus.FAILED, r.status(), r.text());
        assertTrue(r.text().contains("未注入"), r.text());
    }

    @Test
    void dataStatusSwitchesBetweenCoverageAndRefresh() throws Exception {
        DataCoveragePort port = dataset -> new DataCoveragePort.Coverage(
            dataset, 10, 2, LocalDate.of(2026, 11, 20));
        var status = new DataUpdateStatus(id -> null, java.util.Map::of);
        var ability = new DataOpsAbility(new Fake(), new DataCoverage(port), status, null);
        var tool = ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("data_status")).findFirst().orElseThrow();

        assertEquals(Sensitivity.READ, tool.sensitivity());
        var coverage = tool.invoke(Map.of());
        assertEquals(ToolStatus.OK, coverage.status(), coverage.text());
        assertTrue(coverage.text().startsWith("数据覆盖度："), coverage.text());

        var refresh = tool.invoke(Map.of("view", "refresh"));
        assertEquals(ToolStatus.OK, refresh.status(), refresh.text());
        assertTrue(refresh.text().contains("还没有任何任务运行记录"), refresh.text());

        var bad = tool.invoke(Map.of("view", "nope"));
        assertEquals(ToolStatus.FAILED, bad.status(), bad.text());
    }
}
