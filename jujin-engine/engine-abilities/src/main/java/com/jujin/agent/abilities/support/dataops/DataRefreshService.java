package com.jujin.agent.abilities.support.dataops;

import com.jujin.agent.market.port.EventBackfillPort;
import com.jujin.agent.market.port.MarketCollectionPort;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.source.MarketDataRefreshPort;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.port.FundamentalsRefreshPort;
import com.jujin.agent.market.source.SourceRouteProfile;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;

/**
 * 按类别刷新公开数据 —— agent 的"动手"入口。
 *
 * <h2>为什么按类别分，而不是一个 collect()</h2>
 * 四库布局的写入节奏完全不同（日频行情/季频财报与收盘快照/批量派生），
 * 合成一个入口的话，模型无法表达"我只要行情，别去刷新闻"。
 *
 * <p>**非 final**：测试用子类替换 {@code refreshResult} / {@code recomputeFactorsResult}，
 * 避免为了验证状态触发真采集。
 *
 * <h2>纪律</h2>
 * <ul>
 *   <li><b>幂等</b>：底层 upsert 按主键去重，重复刷不会堆行</li>
 *   <li><b>可缩小范围</b>：给了 codes 就只刷这几只（秒级），不给才全市场（几十分钟）</li>
 *   <li><b>如实报告</b>：返回"刷了哪些、多少条、耗时"，失败也照实说，不假装成功</li>
 * </ul>
 */
public class DataRefreshService {

    private static final Logger LOG = LoggerFactory.getLogger(DataRefreshService.class);

    /**
     * 刷新某个市场时要跳过的源：**按台账语义**排除非 LIVE（本地缓存/派生）与
     * 未声明写该市场 KlineStore 的源。刷新只认"真正落库"，只看返回内容会把没落库的源
     * 算成写入成功；这里不再写任何具体源名特例。
     */
    private java.util.Set<String> refreshSkipFor(Market market) {
        var skip = new java.util.LinkedHashSet<String>();
        for (var s : collector.sources()) {
            if (s.mode() != SourceDescriptor.Mode.LIVE) {
                skip.add(s.id());
                continue;
            }
            if (!s.writeBackMarkets().contains(market)) skip.add(s.id());
        }
        return java.util.Set.copyOf(skip);
    }

    /** 本版行情刷新只承诺 CN；非 CN 直接拒绝（读取能力保留）。 */
    private static boolean isCnOnly(java.util.Collection<Market> markets) {
        return markets.stream().allMatch(m -> m == Market.CN);
    }

    private final MarketDataRefreshPort collector;
    private final com.jujin.agent.quant.precompute.FactorPrecomputeService precompute;
    private final FundamentalsRefreshPort fundamentals;
    private final EventBackfillPort events;
    private final MarketCollectionPort snapshots;
    private final StockCatalogPort catalog;

    @Inject
    public DataRefreshService(MarketDataRefreshPort collector,
                              com.jujin.agent.quant.precompute.FactorPrecomputeService precompute,
                              FundamentalsRefreshPort fundamentals,
                              EventBackfillPort events,
                              MarketCollectionPort snapshots,
                              StockCatalogPort catalog) {
        this.collector = collector;
        this.precompute = precompute;
        this.fundamentals = fundamentals;
        this.events = events;
        this.snapshots = snapshots;
        this.catalog = catalog;
    }

    /** 兼容旧测试/裁剪装配：非行情能力为 null 时对应类别明确失败。 */
    public DataRefreshService(MarketDataRefreshPort collector,
                              com.jujin.agent.quant.precompute.FactorPrecomputeService precompute) {
        this(collector, precompute, null, null, null, null);
    }

    /**
     * @param kind       quote / fundamental / event / snapshot
     * @param codes      只刷这些标的（空 = 全市场）
     * @param maxAgeDays 只刷落后超过 N 天的（0 = 只要不是最新就刷）
     */
    public String refresh(String kind, List<String> codes, int maxAgeDays) {
        return refreshResult(kind, codes, maxAgeDays).text();
    }

    /**
     * 结构化刷新：按 code 的循环统计成功/失败；非 quote 类别当前无法刷新 -> FAILED。
     *
     * <p>等价于 {@code refreshResult(kind, codes, maxAgeDays, SourceRouteProfile.QUALITY)}。
     */
    public ToolResult refreshResult(String kind, List<String> codes, int maxAgeDays) {
        return refreshResult(kind, codes, maxAgeDays, SourceRouteProfile.QUALITY);
    }

    /**
     * 带取源策略的结构化刷新。{@code profile} 只作用于 quote；其他类别仍如实返回未接通。
     */
    public ToolResult refreshResult(String kind, List<String> codes, int maxAgeDays,
                                    SourceRouteProfile profile) {
        return refreshResult(kind, codes, maxAgeDays, profile, null);
    }

    /**
     * 带取源策略 + 手工 source 覆盖的结构化刷新。
     *
     * <p>{@code source} 非空时只走这一个网络源：失败/0 根直接 FAILED，**不回落**；
     * 与 profile 同时出现时 source 优先。其他类别不支持 source。
     */
    public ToolResult refreshResult(String kind, List<String> codes, int maxAgeDays,
                                    SourceRouteProfile profile, String source) {
        String k = kind == null ? "" : kind.strip().toLowerCase(Locale.ROOT);
        String src = source == null ? "" : source.strip();
        long start = System.currentTimeMillis();
        if (!src.isEmpty() && !"quote".equals(k)) {
            return ToolResult.failed("source 只支持 kind=quote（收到 kind=" + kind
                + "）：其他类别不接受 source 强制。");
        }
        try {
            return switch (k) {
                case "quote" -> src.isEmpty()
                    ? refreshQuoteResult(codes, maxAgeDays, start, profile)
                    : refreshQuoteWithSource(codes, maxAgeDays, start, profile, src);
                case "fundamental" -> refreshFundamentals(codes, start);
                case "event" -> refreshEvents(codes, maxAgeDays, start);
                case "snapshot" -> refreshSnapshots(codes, start);
                default -> ToolResult.failed(
                    "kind 必须是 quote / fundamental / event / snapshot 之一，收到: " + kind);
            };
        } catch (RuntimeException e) {
            LOG.warn("[dataops] 刷新失败 kind={}: {}", k, e.getMessage());
            return ToolResult.failed("刷新失败（kind=" + k + "）：" + e.getMessage()
                + "\n数据仍是刷新前的状态（幂等，重试安全）。");
        }
    }

    private ToolResult refreshFundamentals(List<String> codes, long start) {
        if (fundamentals == null) {
            return ToolResult.failed("财报刷新未装配（裁剪场景）；data_status 仍可读取已有财报。");
        }
        List<String> target = codes == null || codes.isEmpty()
            ? (catalog == null ? List.of() : catalog.allCnCodes())
            : codes;
        if (target.isEmpty()) {
            return ToolResult.failed("财报刷新需要 codes，或股票目录尚未加载；"
                + "先刷新行情/股票目录，或传 codes=[\"600519\"] 缩小范围。");
        }
        int n = fundamentals.refreshAll(target);
        if (n == 0) {
            return ToolResult.failed("财报刷新没有提交/写入任何股票（上游不可达或无数据）；"
                + "data_status 仍是刷新前的状态。耗时 " + secs(start) + "。");
        }
        String text = "财报刷新已处理 " + n + " 只（终态以 data_status 的 fundamental 日期为准；"
            + "本地提交为异步，云端逐只写入）。";
        return ToolResult.counts(text + " 耗时 " + secs(start) + "。", n, 0);
    }

    private ToolResult refreshEvents(List<String> codes, int maxAgeDays, long start) {
        if (events == null) {
            return ToolResult.failed("事件回填未装配（裁剪场景）；data_status 仍可读取已有事件。");
        }
        if (codes != null && !codes.isEmpty()) {
            return ToolResult.failed("事件回填按日期覆盖全市场，不支持 codes；"
                + "请不传 codes，或先用 search_news/公告工具查看单只股票。");
        }
        int days = maxAgeDays > 0 ? maxAgeDays : 7;
        var to = java.time.LocalDate.now();
        var p = events.start(new EventBackfillPort.Options(to.minusDays(days), to, true, true, 0));
        String text = "事件回填已在后台启动（" + p.phase() + "，"
            + p.percent() + "%）：" + p.message()
            + "；可稍后用 data_status(view=coverage) 看新闻/公告覆盖。";
        return ToolResult.ok(text + " 耗时 " + secs(start) + "。");
    }

    private ToolResult refreshSnapshots(List<String> codes, long start) {
        if (snapshots == null) {
            return ToolResult.failed("快照刷新未装配（裁剪场景）；data_status 仍可读取已有快照。");
        }
        if (codes != null && !codes.isEmpty()) {
            return ToolResult.failed("snapshot 刷新是全市场估值/两融/板块，不支持 codes；"
                + "请不传 codes。");
        }
        var sb = new StringBuilder("快照刷新（全市场）：\n");
        int ok = 0, failed = 0;
        try {
            int n = snapshots.sectors();
            sb.append("  板块: ").append(n).append(" 条\n");
            ok++;
        } catch (RuntimeException e) {
            sb.append("  板块: 失败 — ").append(e.getMessage()).append('\n');
            failed++;
        }
        try {
            int n = snapshots.margin();
            sb.append("  两融: ").append(n).append(" 行\n");
            ok++;
        } catch (RuntimeException e) {
            sb.append("  两融: 失败 — ").append(e.getMessage()).append('\n');
            failed++;
        }
        try {
            int n = snapshots.valuation();
            sb.append("  估值: ").append(n).append(" 行\n");
            ok++;
        } catch (RuntimeException e) {
            sb.append("  估值: 失败 — ").append(e.getMessage()).append('\n');
            failed++;
        }
        sb.append("耗时 ").append(secs(start)).append("；0 行表示上游当前无可写数据，不是失败。");
        return ToolResult.counts(sb.toString(), ok, failed);
    }

    private ToolResult refreshQuoteResult(List<String> codes, int maxAgeDays, long start,
                                          SourceRouteProfile profile) {
        SourceRouteProfile p = SourceRouteProfile.orDefault(profile);
        if (codes == null || codes.isEmpty()) {
            return refreshQuoteAllMarket(maxAgeDays, p, start);
        }
        var nonCn = codes.stream().map(Market::detect).filter(m -> m != Market.CN)
            .distinct().toList();
        if (!nonCn.isEmpty()) {
            return ToolResult.failed("本版行情刷新只支持 CN（收到 " + nonCn
                + "）；HK/US 读取可用、写库暂停 —— 这是能力边界，不是网络无数据。");
        }
        var sb = new StringBuilder("行情按标的刷新（profile=" + p.wireName()
            + "；已排除本地缓存/派生及不写该市场的源）：\n");
        int ok = 0, failed = 0;
        for (String code : codes) {
            try {
                int n = collector.refreshOne(code, p, refreshSkipFor(Market.detect(code)));
                if (n > 0) {
                    sb.append("  ").append(code).append(": ").append(n).append(" 根\n");
                    ok++;
                } else {
                    // 0 根就是没刷到：网络源无数据/失败，不能计成功（本地缓存已排除）。
                    sb.append("  ").append(code)
                      .append(": 0 根（网络源无数据，已排除本地缓存/派生）\n");
                    failed++;
                }
            } catch (Exception e) {
                sb.append("  ").append(code).append(": 失败 — ").append(e.getMessage()).append('\n');
                failed++;
            }
        }
        sb.append("合计 ").append(ok).append(" 成功 / ").append(failed).append(" 失败，耗时 ")
          .append(secs(start)).append("。");
        return ToolResult.counts(sb.toString(), ok, failed);
    }

    /** 校验 source 并走强制单源刷新（失败不回落）。 */
    private ToolResult refreshQuoteWithSource(List<String> codes, int maxAgeDays, long start,
                                              SourceRouteProfile profile, String source) {
        var all = collector.sources();
        MarketDataFeed.SourceInfo info = null;
        for (var s : all) {
            if (s.id().equals(source)) { info = s; break; }
        }
        java.util.Set<Market> targetMarkets = codes == null || codes.isEmpty()
            ? java.util.Set.of(Market.CN)
            : codes.stream().map(Market::detect)
                .collect(java.util.stream.Collectors.toSet());
        if (!isCnOnly(targetMarkets)) {
            return ToolResult.failed("本版行情刷新只支持 CN（收到 " + targetMarkets
                + "）；HK/US 读取可用、写库暂停 —— 这是能力边界，不是网络无数据。");
        }
        if (info == null) {
            return ToolResult.failed("未知 source: " + source + "。可用网络源: "
                + availableNetworkIds(all, targetMarkets) + "（用 data_sources 查看完整台账）");
        }
        if (info.mode() != SourceDescriptor.Mode.LIVE) {
            return ToolResult.failed("source=" + source + " 是 " + info.mode()
                + " 源，不能用于刷新（本地缓存/派生数据不会请求上游）；"
                + "请用 data_sources 查看可用网络源，或走普通采集。");
        }
        if (!info.available()) {
            return ToolResult.failed("source=" + source
                + " 当前不可用（凭证/配置缺失）；请用 data_sources 查看 available/authEnv。");
        }
        if (info.circuitOpen()) {
            return ToolResult.failed("source=" + source
                + " 已被熔断（连续失败）；请等待恢复探测或换一个可用网络源。");
        }
        if (!info.topics().contains(DataTopic.KLINE_DAILY)) {
            return ToolResult.failed("source=" + source + " 不覆盖 KLINE_DAILY，不能用于行情刷新。");
        }
        // 写库市场校验对全市场与按 codes 都生效；只返回内容但不落库的源不算刷新成功。
        for (var m : targetMarkets) {
            if (!info.writeBackMarkets().contains(m)) {
                return ToolResult.failed("source=" + source + " 不写 " + m
                    + " 的 KlineStore，不能用于刷新（只返回内容但不落库的源不算刷新成功）。");
            }
        }
        if (codes == null || codes.isEmpty()) {
            if (!info.markets().contains(Market.CN)) {
                return ToolResult.failed("source=" + source + " 不覆盖 CN 市场，不能用于全市场刷新。");
            }
            return refreshQuoteAllMarketWithSource(maxAgeDays, profile, start, source);
        }
        final MarketDataFeed.SourceInfo resolved = info;
        var unsupported = codes.stream()
            .filter(c -> !resolved.markets().contains(Market.detect(c)))
            .distinct().toList();
        if (!unsupported.isEmpty()) {
            return ToolResult.failed("source=" + source + " 不覆盖以下代码的市场: "
                + String.join(", ", unsupported) + "；请换源或去掉 source。");
        }
        return refreshQuoteCodesWithSource(codes, profile, start, source);
    }

    private static String availableNetworkIds(java.util.List<MarketDataFeed.SourceInfo> sources,
                                              java.util.Set<Market> targetMarkets) {
        var ids = sources.stream()
            .filter(s -> s.mode() == SourceDescriptor.Mode.LIVE)
            .filter(MarketDataFeed.SourceInfo::available)
            .filter(s -> !s.circuitOpen())
            .filter(s -> s.topics().contains(DataTopic.KLINE_DAILY))
            .filter(s -> s.writeBackMarkets().stream().anyMatch(targetMarkets::contains))
            .map(MarketDataFeed.SourceInfo::id)
            .toList();
        return ids.isEmpty() ? "(无)" : String.join(", ", ids);
    }

    private String sourceTail(String source, SourceRouteProfile profile) {
        if (profile == null) return "（source=" + source + "；强制单源，失败不回落）";
        return "（source=" + source + "；source 优先，profile=" + profile.wireName() + " 未参与）";
    }

    private ToolResult refreshQuoteCodesWithSource(List<String> codes, SourceRouteProfile profile,
                                                   long start, String source) {
        var sb = new StringBuilder("行情按标的刷新" + sourceTail(source, profile)
            + "（已排除本地缓存及不写该市场的源）：\n");
        int ok = 0, failed = 0;
        for (String code : codes) {
            try {
                int n = collector.refreshOne(code, SourceRouteProfile.orDefault(profile),
                    refreshSkipFor(Market.detect(code)), java.util.Set.of(source));
                if (n > 0) {
                    sb.append("  ").append(code).append(": ").append(n).append(" 根\n");
                    ok++;
                } else {
                    sb.append("  ").append(code)
                      .append(": 0 根（指定源无数据，不回落）\n");
                    failed++;
                }
            } catch (Exception e) {
                sb.append("  ").append(code).append(": 失败 — ").append(e.getMessage()).append('\n');
                failed++;
            }
        }
        sb.append("合计 ").append(ok).append(" 成功 / ").append(failed)
          .append(" 失败，耗时 ").append(secs(start)).append("。");
        return ToolResult.counts(sb.toString(), ok, failed);
    }

    private ToolResult refreshQuoteAllMarketWithSource(int maxAgeDays, SourceRouteProfile profile,
                                                       long start, String source) {
        var p = SourceRouteProfile.orDefault(profile);
        var skip = refreshSkipFor(Market.CN);
        var r = maxAgeDays > 0
            ? collector.refreshAllIfStale(maxAgeDays, p, skip, java.util.Set.of(source))
            : collector.refreshAll(p, skip, java.util.Set.of(source));
        String tail = sourceTail(source, profile);
        String stats = "写入 " + r.bars() + " 根 / 成功 " + r.succeeded() + " 只 / 失败 "
            + r.failed() + " 只 / 跳过 " + r.skipped() + " 只";
        if (r.bars() > 0 && r.failed() > 0) {
            return ToolResult.counts("行情全市场刷新部分完成" + tail + "：" + stats
                + "，耗时 " + secs(start) + "。", r.succeeded(), r.failed());
        }
        if (r.bars() > 0) {
            return ToolResult.ok("行情全市场刷新完成" + tail + "：" + stats
                + "，耗时 " + secs(start) + "。");
        }
        if (r.skipped() > 0 && r.failed() == 0) {
            return ToolResult.ok("没有需要刷新的标的：全部已是最新" + tail + "（跳过 "
                + r.skipped() + " 只），耗时 " + secs(start) + "。");
        }
        if (r.total() == 0) {
            return ToolResult.failed("行情全市场刷新失败" + tail
                + "：股票列表尚未加载或为空，请先确认股票索引可用。");
        }
        return ToolResult.failed("强制单源 " + source + " 未取到数据" + tail
            + "：写入 0 根 / 失败 " + r.failed() + " 只，耗时 " + secs(start) + "。"
            + "\n按 source 语义不回落其他源；可换源或去掉 source 重试。");
    }

    /**
     * 全市场 quote 刷新：按 CollectResult 区分「真刷新 / 部分失败 / 全部已最新 / 列表为空 / 网络无数据」。
     *
     * <p>关键：`max_age_days>0` 且全部新鲜时是正常 no-op，必须返回 OK（已是最新），
     * 不能因为 bars=0 就报 FAILED —— refresh_data 在 STRUCTURED_TOOLS 里，假失败会被当成失败证据。
     */
    private ToolResult refreshQuoteAllMarket(int maxAgeDays, SourceRouteProfile p, long start) {
        var skip = refreshSkipFor(Market.CN);
        var r = maxAgeDays > 0
            ? collector.refreshAllIfStale(maxAgeDays, p, skip)
            : collector.refreshAll(p, skip);
        String tail = "（profile=" + p.wireName()
            + "；已排除本地缓存/派生及未声明写 CN 的源）";
        String stats = "写入 " + r.bars() + " 根 / 成功 " + r.succeeded() + " 只 / 失败 "
            + r.failed() + " 只 / 跳过 " + r.skipped() + " 只";

        if (r.bars() > 0) {
            if (r.failed() > 0) {
                return ToolResult.counts("行情全市场刷新部分完成" + tail + "：" + stats
                    + "，耗时 " + secs(start) + "。\n未取到数据的标的可稍后重试；全市场采集不含指数。",
                    r.succeeded(), r.failed());
            }
            return ToolResult.ok("行情全市场刷新完成" + tail + "：" + stats
                + "，耗时 " + secs(start) + "。\n全市场采集不含指数，指数走其它链路。");
        }
        if (r.skipped() > 0 && r.failed() == 0) {
            return ToolResult.ok("没有需要刷新的标的：全部已是最新" + tail + "（跳过 "
                + r.skipped() + " 只），耗时 " + secs(start) + "。");
        }
        if (r.total() == 0) {
            return ToolResult.failed("行情全市场刷新失败" + tail
                + "：股票列表尚未加载或为空，请先确认股票索引可用。");
        }
        // 0 根且确实尝试过标的（含"部分新鲜 + 部分失败"的混合场景）：如实报失败，不能只说已是最新。
        String skippedNote = r.skipped() > 0 ? "跳过 " + r.skipped() + " 只新鲜标的 / " : "";
        return ToolResult.failed("行情全市场刷新未取到数据" + tail + "：" + skippedNote
            + "失败 " + r.failed() + " 只，耗时 " + secs(start) + "。"
            + "\n网络源无数据/失败；不会用本地旧数据冒充刷新成功。");
    }

    private String notWired(String kind, String why) {
        return "该类数据当前**不能**通过工具刷新：" + why + "。\n"
            + "如果用户确实需要最新数据，请说明现状（不要假装已刷新），"
            + "并建议用行情（quote）先补，或在有采集链路时手动触发。";
    }

    private static String secs(long start) {
        long ms = System.currentTimeMillis() - start;
        return ms < 60_000 ? (ms / 1000.0) + "s" : (ms / 60_000.0) + "min";
    }

    /**
     * 因子重算（写 `factor.db`）。
     *
     * <p><b>先做就绪检查再重算</b>：预计算对行情/财报有前置要求，硬跑会得到一堆"跳过"的因子，
     * 而调用方（模型）看不到跳过原因 —— 所以把 issues 原样报回去。
     *
     * <p>同步执行（约 8 分钟 / 727 交易日）：工具调用要等结果，
     * 异步返回"已提交"会让模型以为因子已经好了 —— 那是最坏的体验（读到旧因子还以为新）。
     */
    public String recomputeFactors(String from, String to) {
        return recomputeFactorsResult(from, to).text();
    }

    /** 结构化重算：ready / skipped 因子数作为 succeeded / failed。 */
    public ToolResult recomputeFactorsResult(String from, String to) {
        if (com.jujin.agent.quant.precompute.FactorPrecomputeService.isRunning()) {
            return ToolResult.failed(
                "因子预计算**正在进行中**，不要重复触发。稍后用 data_status(view=coverage) 看 factor 库的 as_of 是否推进。");
        }
        java.time.LocalDate f = from == null || from.isBlank()
            ? java.time.LocalDate.now().minusYears(3) : java.time.LocalDate.parse(from);
        java.time.LocalDate t = to == null || to.isBlank()
            ? java.time.LocalDate.now() : java.time.LocalDate.parse(to);
        long start = System.currentTimeMillis();
        try {
            var readiness = precompute.checkReadiness(f, t);
            if (!readiness.ready() && !readiness.issues().isEmpty()) {
                LOG.warn("[dataops] 预计算就绪检查有问题: {}", readiness.issues());
            }
            precompute.precomputeAll(f, t);
            var sb = new StringBuilder("因子重算完成 [").append(f).append(" → ").append(t)
                .append("]，耗时 ").append(secs(start)).append("。\n");
            int ready = readiness.readyFactors().size();
            int skipped = readiness.skippedFactors().size();
            if (!readiness.ready()) {
                sb.append("⚠️ 就绪检查未完全通过，以下因子被跳过（结果里它们会是缺的）：\n");
                readiness.skippedFactors().keySet().forEach(k -> sb.append("  - ").append(k).append('\n'));
                readiness.issues().forEach(i -> sb.append("  原因: ").append(i).append('\n'));
            }
            return ToolResult.counts(sb.toString(), ready, skipped);
        } catch (RuntimeException e) {
            return ToolResult.failed("因子重算失败：" + e.getMessage()
                + "\n（行情可能还没补齐；先 data_status(view=coverage) 看 quote 的新鲜度。）");
        }
    }
}
