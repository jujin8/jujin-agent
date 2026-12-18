package com.jujin.agent.market.source;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.port.EventBackfillPort;
import com.jujin.agent.market.port.FundamentalsRefreshPort;
import com.jujin.agent.market.port.MarketCollectionPort;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 按类别刷新公开数据 —— 应用编排层，只返回类型化结果，不生成工具文案。
 *
 * <p>为什么按类别分：四库布局的写入节奏完全不同（日频行情 / 季频财报与收盘快照 /
 * 批量派生），合成一个入口的话调用方无法表达“我只要行情，别去刷新闻”。
 *
 * <p>职责边界：
 * <ul>
 *   <li>取源台账语义（只允许 LIVE 且声明写该市场的源）在这里；</li>
 *   <li>quote 的 CN-only 能力边界在这里；</li>
 *   <li>每类刷新的成功/失败计数与失败原因在这里；</li>
 *   <li>参数解析、用户文案与 ToolResult 在工具适配层。</li>
 * </ul>
 */
public final class MarketDataRefreshService {

    private static final Logger LOG = LoggerFactory.getLogger(MarketDataRefreshService.class);

    public enum Status { OK, PARTIAL, UP_TO_DATE, FAILED }

    /** 失败原因；{@code detail} 是渲染所需的上下文（源 id、市场、可用源列表等）。 */
    public record Failure(Kind kind, String detail) {
        public enum Kind {
            NON_CN,
            UNKNOWN_SOURCE,
            SOURCE_NOT_LIVE,
            SOURCE_UNAVAILABLE,
            SOURCE_CIRCUIT_OPEN,
            SOURCE_NO_KLINE,
            SOURCE_NO_WRITEBACK,
            SOURCE_NO_MARKET,
            CATALOG_EMPTY,
            UPSTREAM_EMPTY,
            NO_DATA,
            SOURCE_NO_CODE_MARKET,
            NOT_WIRED
        }
    }

    /** 单只标的的刷新结果；{@code bars=0} 且无异常表示网络源没有数据。 */
    public record CodeRefresh(String code, int bars, String error) {}

    /** quote 刷新结果；全市场路径用 bars/succeeded/failed/skipped/total，按标的路径用 codes。 */
    public record QuoteRefresh(Status status, List<CodeRefresh> codes,
                               int bars, int succeeded, int failed, int skipped, int total,
                               Failure failure) {}

    public record FundamentalRefresh(int processed, Failure failure) {}

    public record EventRefresh(String phase, int percent, String message) {}

    public record DatasetRefresh(String dataset, int rows, String error) {}

    public record SnapshotRefresh(List<DatasetRefresh> datasets) {}

    private final MarketDataRefreshPort collector;
    private final FundamentalsRefreshPort fundamentals;
    private final EventBackfillPort events;
    private final MarketCollectionPort snapshots;
    private final StockCatalogPort catalog;

    @Inject
    public MarketDataRefreshService(MarketDataRefreshPort collector,
                                    FundamentalsRefreshPort fundamentals,
                                    EventBackfillPort events,
                                    MarketCollectionPort snapshots,
                                    StockCatalogPort catalog) {
        this.collector = collector;
        this.fundamentals = fundamentals;
        this.events = events;
        this.snapshots = snapshots;
        this.catalog = catalog;
    }

    // ── quote ────────────────────────────────────────────────

    /**
     * 行情刷新。
     *
     * @param codes      空 = 全市场
     * @param source     非空 = 强制单源（失败不回落）；仅 quote 支持
     * @param maxAgeDays 只刷落后超过 N 天的（0 = 只要不是最新就刷）
     */
    public QuoteRefresh refreshQuote(List<String> codes, int maxAgeDays,
                                     SourceRouteProfile profile, String source) {
        SourceRouteProfile p = SourceRouteProfile.orDefault(profile);
        String src = source == null ? "" : source.strip();
        boolean all = codes == null || codes.isEmpty();
        Set<Market> targetMarkets = all ? Set.of(Market.CN)
            : codes.stream().map(Market::detect).collect(Collectors.toCollection(LinkedHashSet::new));

        if (!isCnOnly(targetMarkets)) {
            return failedQuote(Failure.Kind.NON_CN, joinMarkets(targetMarkets));
        }
        if (!src.isEmpty()) {
            return refreshQuoteWithSource(codes, all, maxAgeDays, p, src, targetMarkets);
        }
        return all ? refreshAllMarket(maxAgeDays, p) : refreshCodes(codes, p);
    }

    private QuoteRefresh refreshCodes(List<String> codes, SourceRouteProfile profile) {
        var lines = new ArrayList<CodeRefresh>();
        int succeeded = 0, failed = 0;
        for (String code : codes) {
            try {
                int bars = collector.refreshOne(code, profile, skipFor(Market.detect(code)));
                if (bars > 0) {
                    lines.add(new CodeRefresh(code, bars, null));
                    succeeded++;
                } else {
                    // 0 根就是没刷到：网络源无数据/失败，不能计成功（本地缓存已排除）。
                    lines.add(new CodeRefresh(code, 0, null));
                    failed++;
                }
            } catch (Exception e) {
                lines.add(new CodeRefresh(code, 0, e.getMessage()));
                failed++;
            }
        }
        return new QuoteRefresh(statusOf(succeeded, failed), List.copyOf(lines),
            0, succeeded, failed, 0, codes.size(), null);
    }

    private QuoteRefresh refreshAllMarket(int maxAgeDays, SourceRouteProfile profile) {
        var result = maxAgeDays > 0
            ? collector.refreshAllIfStale(maxAgeDays, profile, skipFor(Market.CN))
            : collector.refreshAll(profile, skipFor(Market.CN));
        return allMarketResult(result, null);
    }

    private QuoteRefresh refreshQuoteWithSource(List<String> codes, boolean all, int maxAgeDays,
                                                SourceRouteProfile profile, String source,
                                                Set<Market> targetMarkets) {
        MarketDataFeed.SourceInfo info = null;
        var sources = collector.sources();
        for (var candidate : sources) {
            if (candidate.id().equals(source)) {
                info = candidate;
                break;
            }
        }
        if (info == null) {
            return failedQuote(Failure.Kind.UNKNOWN_SOURCE,
                availableNetworkIds(sources, targetMarkets));
        }
        if (info.mode() != SourceDescriptor.Mode.LIVE) {
            return failedQuote(Failure.Kind.SOURCE_NOT_LIVE, info.mode().name());
        }
        if (!info.available()) {
            return failedQuote(Failure.Kind.SOURCE_UNAVAILABLE, source);
        }
        if (info.circuitOpen()) {
            return failedQuote(Failure.Kind.SOURCE_CIRCUIT_OPEN, source);
        }
        if (!info.topics().contains(DataTopic.KLINE_DAILY)) {
            return failedQuote(Failure.Kind.SOURCE_NO_KLINE, source);
        }
        for (var market : targetMarkets) {
            if (!info.writeBackMarkets().contains(market)) {
                return failedQuote(Failure.Kind.SOURCE_NO_WRITEBACK, market.name());
            }
        }
        if (all) {
            if (!info.markets().contains(Market.CN)) {
                return failedQuote(Failure.Kind.SOURCE_NO_MARKET, source);
            }
            var result = maxAgeDays > 0
                ? collector.refreshAllIfStale(maxAgeDays, profile, skipFor(Market.CN), Set.of(source))
                : collector.refreshAll(profile, skipFor(Market.CN), Set.of(source));
            return allMarketResult(result, source);
        }
        final MarketDataFeed.SourceInfo resolved = info;
        var unsupported = codes.stream()
            .filter(code -> !resolved.markets().contains(Market.detect(code)))
            .distinct()
            .toList();
        if (!unsupported.isEmpty()) {
            return failedQuote(Failure.Kind.SOURCE_NO_CODE_MARKET,
                String.join(", ", unsupported));
        }
        return refreshCodesWithSource(codes, profile, source);
    }

    private QuoteRefresh refreshCodesWithSource(List<String> codes, SourceRouteProfile profile,
                                                String source) {
        var lines = new ArrayList<CodeRefresh>();
        int succeeded = 0, failed = 0;
        for (String code : codes) {
            try {
                int bars = collector.refreshOne(code, profile,
                    skipFor(Market.detect(code)), Set.of(source));
                if (bars > 0) {
                    lines.add(new CodeRefresh(code, bars, null));
                    succeeded++;
                } else {
                    lines.add(new CodeRefresh(code, 0, null));
                    failed++;
                }
            } catch (Exception e) {
                lines.add(new CodeRefresh(code, 0, e.getMessage()));
                failed++;
            }
        }
        return new QuoteRefresh(statusOf(succeeded, failed), List.copyOf(lines),
            0, succeeded, failed, 0, codes.size(), null);
    }

    private QuoteRefresh allMarketResult(MarketDataRefreshPort.Result result, String source) {
        var status = result.bars() > 0
            ? (result.failed() > 0 ? Status.PARTIAL : Status.OK)
            : (result.skipped() > 0 && result.failed() == 0
                ? Status.UP_TO_DATE : Status.FAILED);
        Failure failure = null;
        if (status == Status.FAILED) {
            failure = result.total() == 0
                ? new Failure(Failure.Kind.CATALOG_EMPTY, null)
                : new Failure(Failure.Kind.NO_DATA, null);
        }
        return new QuoteRefresh(status, List.of(), result.bars(), result.succeeded(),
            result.failed(), result.skipped(), result.total(), failure);
    }

    private static QuoteRefresh failedQuote(Failure.Kind kind, String detail) {
        return new QuoteRefresh(Status.FAILED, List.of(), 0, 0, 0, 0, 0,
            new Failure(kind, detail));
    }

    private static Status statusOf(int succeeded, int failed) {
        if (failed <= 0) return Status.OK;
        return succeeded <= 0 ? Status.FAILED : Status.PARTIAL;
    }

    // ── 其他类别 ─────────────────────────────────────────────

    public FundamentalRefresh refreshFundamentals(List<String> codes) {
        if (fundamentals == null) {
            return new FundamentalRefresh(0, new Failure(Failure.Kind.NOT_WIRED, null));
        }
        List<String> target = codes == null || codes.isEmpty()
            ? (catalog == null ? List.of() : catalog.allCnCodes())
            : codes;
        if (target.isEmpty()) {
            return new FundamentalRefresh(0, new Failure(Failure.Kind.CATALOG_EMPTY, null));
        }
        int processed = fundamentals.refreshAll(target);
        return processed == 0
            ? new FundamentalRefresh(0, new Failure(Failure.Kind.UPSTREAM_EMPTY, null))
            : new FundamentalRefresh(processed, null);
    }

    public EventRefresh refreshEvents(int maxAgeDays) {
        if (events == null) return null;
        int days = maxAgeDays > 0 ? maxAgeDays : 7;
        var to = MarketTime.today();
        var progress = events.start(new EventBackfillPort.Options(
            to.minusDays(days), to, true, true, 0));
        return new EventRefresh(progress.phase(), progress.percent(), progress.message());
    }

    public SnapshotRefresh refreshSnapshots() {
        if (snapshots == null) return null;
        var datasets = new ArrayList<DatasetRefresh>();
        datasets.add(dataset("sectors", snapshots::sectors));
        datasets.add(dataset("margin", snapshots::margin));
        datasets.add(dataset("valuation", snapshots::valuation));
        return new SnapshotRefresh(List.copyOf(datasets));
    }

    private static DatasetRefresh dataset(String name, DatasetCall call) {
        try {
            return new DatasetRefresh(name, call.rows(), null);
        } catch (RuntimeException e) {
            return new DatasetRefresh(name, 0, e.getMessage());
        }
    }

    @FunctionalInterface
    private interface DatasetCall {
        int rows();
    }

    // ── 取源语义 ─────────────────────────────────────────────

    /**
     * 刷新某个市场时要跳过的源：按台账语义排除非 LIVE（本地缓存/派生）与
     * 未声明写该市场 KlineStore 的源。刷新只认“真正落库”。
     */
    Set<String> skipFor(Market market) {
        var skip = new LinkedHashSet<String>();
        for (var source : collector.sources()) {
            if (source.mode() != SourceDescriptor.Mode.LIVE) {
                skip.add(source.id());
                continue;
            }
            if (!source.writeBackMarkets().contains(market)) skip.add(source.id());
        }
        return Set.copyOf(skip);
    }

    private static boolean isCnOnly(Iterable<Market> markets) {
        for (var market : markets) if (market != Market.CN) return false;
        return true;
    }

    private static String joinMarkets(Set<Market> markets) {
        return markets.stream().map(Enum::name).collect(Collectors.joining(", "));
    }

    private static String availableNetworkIds(List<MarketDataFeed.SourceInfo> sources,
                                              Set<Market> targetMarkets) {
        var ids = sources.stream()
            .filter(source -> source.mode() == SourceDescriptor.Mode.LIVE)
            .filter(MarketDataFeed.SourceInfo::available)
            .filter(source -> !source.circuitOpen())
            .filter(source -> source.topics().contains(DataTopic.KLINE_DAILY))
            .filter(source -> source.writeBackMarkets().stream().anyMatch(targetMarkets::contains))
            .map(MarketDataFeed.SourceInfo::id)
            .toList();
        return ids.isEmpty() ? "(无)" : String.join(", ", ids);
    }
}
