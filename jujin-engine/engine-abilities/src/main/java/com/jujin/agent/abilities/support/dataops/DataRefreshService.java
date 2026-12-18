package com.jujin.agent.abilities.support.dataops;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.source.MarketDataRefreshService;
import com.jujin.agent.market.source.SourceRouteProfile;
import com.jujin.agent.quant.precompute.FactorPrecomputeService;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;

/**
 * `refresh_data` 的工具适配层 —— 解析 kind/source、把刷新结果渲染成用户文案。
 *
 * <p>真正的刷新编排与取源语义在 {@link MarketDataRefreshService}：
 * 本类不再决定“哪些源能写哪个市场”，也不逐只调用采集器；只负责把类型化结果
 * 翻译成 {@link ToolResult}。因子重算仍由这里调用 {@link FactorPrecomputeService}。
 *
 * <p>**非 final**：测试用子类替换 {@code refreshResult} / {@code recomputeFactorsResult}，
 * 避免为了验证状态触发真采集。
 */
public class DataRefreshService {

    private static final Logger LOG = LoggerFactory.getLogger(DataRefreshService.class);

    private final MarketDataRefreshService market;
    private final FactorPrecomputeService precompute;

    @Inject
    public DataRefreshService(MarketDataRefreshService market,
                              FactorPrecomputeService precompute) {
        this.market = market;
        this.precompute = precompute;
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

    /** 带取源策略的结构化刷新。{@code profile} 只作用于 quote；其他类别仍如实返回未接通。 */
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
                case "quote" -> quoteResult(codes, maxAgeDays, profile, src, start);
                case "fundamental" -> fundamentalResult(codes, start);
                case "event" -> eventResult(codes, maxAgeDays, start);
                case "snapshot" -> snapshotResult(codes, start);
                default -> ToolResult.failed(
                    "kind 必须是 quote / fundamental / event / snapshot 之一，收到: " + kind);
            };
        } catch (RuntimeException e) {
            LOG.warn("[dataops] 刷新失败 kind={}: {}", k, e.getMessage());
            return ToolResult.failed("刷新失败（kind=" + k + "）：" + e.getMessage()
                + "\n数据仍是刷新前的状态（幂等，重试安全）。");
        }
    }

    // ── quote ────────────────────────────────────────────────

    private ToolResult quoteResult(List<String> codes, int maxAgeDays,
                                   SourceRouteProfile profile, String source, long start) {
        var result = market.refreshQuote(codes, maxAgeDays, profile, source);
        if (result.failure() != null) {
            return ToolResult.failed(failureText(result.failure(), source));
        }
        boolean forced = !source.isEmpty();
        String tail = forced ? sourceTail(source, profile)
            : "（profile=" + SourceRouteProfile.orDefault(profile).wireName()
                + "；已排除本地缓存/派生及未声明写 CN 的源）";

        if (!result.codes().isEmpty()) {
            var sb = new StringBuilder(forced
                ? "行情按标的刷新" + sourceTail(source, profile)
                    + "（已排除本地缓存及不写该市场的源）：\n"
                : "行情按标的刷新（profile=" + SourceRouteProfile.orDefault(profile).wireName()
                    + "；已排除本地缓存/派生及不写该市场的源）：\n");
            for (var code : result.codes()) {
                if (code.error() != null) {
                    sb.append("  ").append(code.code()).append(": 失败 — ")
                        .append(code.error()).append('\n');
                } else if (code.bars() > 0) {
                    sb.append("  ").append(code.code()).append(": ")
                        .append(code.bars()).append(" 根\n");
                } else {
                    sb.append("  ").append(code.code()).append(": 0 根（")
                        .append(forced ? "指定源无数据，不回落" : "网络源无数据，已排除本地缓存/派生")
                        .append("）\n");
                }
            }
            sb.append("合计 ").append(result.succeeded()).append(" 成功 / ")
                .append(result.failed()).append(" 失败，耗时 ").append(secs(start)).append("。");
            return ToolResult.counts(sb.toString(), result.succeeded(), result.failed());
        }
        return allMarketResult(result, forced, source, tail, start);
    }

    private ToolResult allMarketResult(MarketDataRefreshService.QuoteRefresh result,
                                       boolean forced, String source, String tail, long start) {
        String stats = "写入 " + result.bars() + " 根 / 成功 " + result.succeeded()
            + " 只 / 失败 " + result.failed() + " 只 / 跳过 " + result.skipped() + " 只";
        return switch (result.status()) {
            case PARTIAL -> ToolResult.counts("行情全市场刷新部分完成" + tail + "：" + stats
                + "，耗时 " + secs(start) + "。"
                + (forced ? "" : "\n未取到数据的标的可稍后重试；全市场采集不含指数。"),
                result.succeeded(), result.failed());
            case OK -> ToolResult.ok("行情全市场刷新完成" + tail + "：" + stats
                + "，耗时 " + secs(start) + "。"
                + (forced ? "" : "\n全市场采集不含指数，指数走其它链路。"));
            case UP_TO_DATE -> ToolResult.ok("没有需要刷新的标的：全部已是最新" + tail + "（跳过 "
                + result.skipped() + " 只），耗时 " + secs(start) + "。");
            case FAILED -> result.failure() != null
                && result.failure().kind() == MarketDataRefreshService.Failure.Kind.CATALOG_EMPTY
                ? ToolResult.failed("行情全市场刷新失败" + tail
                    + "：股票列表尚未加载或为空，请先确认股票索引可用。")
                : forced
                    ? ToolResult.failed("强制单源 " + source + " 未取到数据" + tail
                        + "：写入 0 根 / 失败 " + result.failed() + " 只，耗时 "
                        + secs(start) + "。"
                        + "\n按 source 语义不回落其他源；可换源或去掉 source 重试。")
                    : ToolResult.failed("行情全市场刷新未取到数据" + tail + "："
                        + (result.skipped() > 0 ? "跳过 " + result.skipped() + " 只新鲜标的 / " : "")
                        + "失败 " + result.failed() + " 只，耗时 " + secs(start) + "。"
                        + "\n网络源无数据/失败；不会用本地旧数据冒充刷新成功。");
        };
    }

    private static String failureText(MarketDataRefreshService.Failure failure, String source) {
        return switch (failure.kind()) {
            case NON_CN -> "本版行情刷新只支持 CN（收到 " + failure.detail()
                + "）；HK/US 读取可用、写库暂停 —— 这是能力边界，不是网络无数据。";
            case UNKNOWN_SOURCE -> "未知 source: " + source + "。可用网络源: "
                + failure.detail() + "（用 data_sources 查看完整台账）";
            case SOURCE_NOT_LIVE -> "source=" + source + " 是 " + failure.detail()
                + " 源，不能用于刷新（本地缓存/派生数据不会请求上游）；"
                + "请用 data_sources 查看可用网络源，或走普通采集。";
            case SOURCE_UNAVAILABLE -> "source=" + source
                + " 当前不可用（凭证/配置缺失）；请用 data_sources 查看 available/authEnv。";
            case SOURCE_CIRCUIT_OPEN -> "source=" + source
                + " 已被熔断（连续失败）；请等待恢复探测或换一个可用网络源。";
            case SOURCE_NO_KLINE -> "source=" + source
                + " 不覆盖 KLINE_DAILY，不能用于行情刷新。";
            case SOURCE_NO_WRITEBACK -> "source=" + source + " 不写 " + failure.detail()
                + " 的 KlineStore，不能用于刷新（只返回内容但不落库的源不算刷新成功）。";
            case SOURCE_NO_MARKET -> "source=" + source + " 不覆盖 CN 市场，不能用于全市场刷新。";
            case SOURCE_NO_CODE_MARKET -> "source=" + source + " 不覆盖以下代码的市场: "
                + failure.detail() + "；请换源或去掉 source。";
            case CATALOG_EMPTY -> "股票列表尚未加载或为空，请先确认股票索引可用。";
            case UPSTREAM_EMPTY -> "上游不可达或无数据。";
            case NOT_WIRED -> "该类数据当前未接通刷新。";
            case NO_DATA -> "网络源无数据/失败。";
        };
    }

    private static String sourceTail(String source, SourceRouteProfile profile) {
        if (profile == null) return "（source=" + source + "；强制单源，失败不回落）";
        return "（source=" + source + "；source 优先，profile=" + profile.wireName() + " 未参与）";
    }

    // ── 其他类别 ─────────────────────────────────────────────

    private ToolResult fundamentalResult(List<String> codes, long start) {
        var result = market.refreshFundamentals(codes);
        if (result.failure() != null) {
            return ToolResult.failed(switch (result.failure().kind()) {
                case NOT_WIRED -> "财报刷新未装配（裁剪场景）；data_status 仍可读取已有财报。";
                case CATALOG_EMPTY -> "财报刷新需要 codes，或股票目录尚未加载；"
                    + "先刷新行情/股票目录，或传 codes=[\"600519\"] 缩小范围。";
                default -> "财报刷新没有提交/写入任何股票（上游不可达或无数据）；"
                    + "data_status 仍是刷新前的状态。耗时 " + secs(start) + "。";
            });
        }
        String text = "财报刷新已处理 " + result.processed()
            + " 只（终态以 data_status 的 fundamental 日期为准；"
            + "本地提交为异步，云端逐只写入）。";
        return ToolResult.counts(text + " 耗时 " + secs(start) + "。", result.processed(), 0);
    }

    private ToolResult eventResult(List<String> codes, int maxAgeDays, long start) {
        if (codes != null && !codes.isEmpty()) {
            return ToolResult.failed("事件回填按日期覆盖全市场，不支持 codes；"
                + "请不传 codes，或先用 search_news/公告工具查看单只股票。");
        }
        var result = market.refreshEvents(maxAgeDays);
        if (result == null) {
            return ToolResult.failed("事件回填未装配（裁剪场景）；data_status 仍可读取已有事件。");
        }
        String text = "事件回填已在后台启动（" + result.phase() + "，"
            + result.percent() + "%）：" + result.message()
            + "；可稍后用 data_status(view=coverage) 看新闻/公告覆盖。";
        return ToolResult.ok(text + " 耗时 " + secs(start) + "。");
    }

    private ToolResult snapshotResult(List<String> codes, long start) {
        if (codes != null && !codes.isEmpty()) {
            return ToolResult.failed("snapshot 刷新是全市场估值/两融/板块，不支持 codes；"
                + "请不传 codes。");
        }
        var result = market.refreshSnapshots();
        if (result == null) {
            return ToolResult.failed("快照刷新未装配（裁剪场景）；data_status 仍可读取已有快照。");
        }
        var sb = new StringBuilder("快照刷新（全市场）：\n");
        int ok = 0, failed = 0;
        for (var dataset : result.datasets()) {
            String label = label(dataset.dataset());
            String unit = "sectors".equals(dataset.dataset()) ? " 条" : " 行";
            if (dataset.error() == null) {
                sb.append("  ").append(label).append(": ").append(dataset.rows())
                    .append(unit).append('\n');
                ok++;
            } else {
                sb.append("  ").append(label).append(": 失败 — ")
                    .append(dataset.error()).append('\n');
                failed++;
            }
        }
        sb.append("耗时 ").append(secs(start)).append("；0 行表示上游当前无可写数据，不是失败。");
        return ToolResult.counts(sb.toString(), ok, failed);
    }

    private static String label(String dataset) {
        return switch (dataset) {
            case "sectors" -> "板块";
            case "margin" -> "两融";
            case "valuation" -> "估值";
            default -> dataset;
        };
    }

    private static String secs(long start) {
        long ms = System.currentTimeMillis() - start;
        return ms < 60_000 ? (ms / 1000.0) + "s" : (ms / 60_000.0) + "min";
    }

    // ── 因子重算 ─────────────────────────────────────────────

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
        if (FactorPrecomputeService.isRunning()) {
            return ToolResult.failed(
                "因子预计算**正在进行中**，不要重复触发。稍后用 data_status(view=coverage) 看 factor 库的 as_of 是否推进。");
        }
        java.time.LocalDate f = from == null || from.isBlank()
            ? MarketTime.today().minusYears(3) : java.time.LocalDate.parse(from);
        java.time.LocalDate t = to == null || to.isBlank()
            ? MarketTime.today() : java.time.LocalDate.parse(to);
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
