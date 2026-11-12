package com.jujin.agent.abilities.support.dataops;

import com.jujin.agent.market.collect.DataCollector;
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
 * 五个库的写入节奏完全不同（日频/季频/批量/事件/收盘一次），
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

    private final DataCollector collector;
    private final com.jujin.agent.quant.precompute.FactorPrecomputeService precompute;

    @Inject
    public DataRefreshService(DataCollector collector,
                              com.jujin.agent.quant.precompute.FactorPrecomputeService precompute) {
        this.collector = collector;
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
     */
    public ToolResult refreshResult(String kind, List<String> codes, int maxAgeDays) {
        String k = kind == null ? "" : kind.strip().toLowerCase(Locale.ROOT);
        long start = System.currentTimeMillis();
        try {
            return switch (k) {
                case "quote" -> refreshQuoteResult(codes, maxAgeDays, start);
                case "fundamental" -> ToolResult.failed(
                    notWired("fundamental", "财报采集走财务链路（季频），当前未暴露为按需刷新"));
                case "event" -> ToolResult.failed(
                    notWired("event", "新闻/公告采集器尚未接入本工具（第 3 步迁移 JSONL 后接入）"));
                case "snapshot" -> ToolResult.failed(
                    notWired("snapshot", "估值/两融/板块采集器尚未接入本工具（同上）"));
                default -> ToolResult.failed(
                    "kind 必须是 quote / fundamental / event / snapshot 之一，收到: " + kind);
            };
        } catch (RuntimeException e) {
            LOG.warn("[dataops] 刷新失败 kind={}: {}", k, e.getMessage());
            return ToolResult.failed("刷新失败（kind=" + k + "）：" + e.getMessage()
                + "\n数据仍是刷新前的状态（幂等，重试安全）。");
        }
    }

    private ToolResult refreshQuoteResult(List<String> codes, int maxAgeDays, long start) {
        if (codes == null || codes.isEmpty()) {
            int n = maxAgeDays > 0 ? collector.collectAllIfStale(maxAgeDays) : collector.collectAll();
            return ToolResult.ok("行情全市场刷新完成：写入 " + n + " 根，耗时 " + secs(start) + "。"
                + "\n注意：全市场采集不含指数；指数用 refresh_data(kind=quote) 之外的链路。");
        }
        var sb = new StringBuilder("行情按标的刷新：\n");
        int ok = 0, failed = 0;
        for (String code : codes) {
            try {
                int n = collector.collectOne(code);
                sb.append("  ").append(code).append(": ").append(n).append(" 根\n");
                ok++;
            } catch (Exception e) {
                sb.append("  ").append(code).append(": 失败 — ").append(e.getMessage()).append('\n');
                failed++;
            }
        }
        sb.append("合计 ").append(ok).append(" 成功 / ").append(failed).append(" 失败，耗时 ")
          .append(secs(start)).append("。");
        return ToolResult.counts(sb.toString(), ok, failed);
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
                "因子预计算**正在进行中**，不要重复触发。稍后用 data_coverage 看 factor 库的 as_of 是否推进。");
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
                + "\n（行情可能还没补齐；先 data_coverage 看 quote 的新鲜度。）");
        }
    }
}
