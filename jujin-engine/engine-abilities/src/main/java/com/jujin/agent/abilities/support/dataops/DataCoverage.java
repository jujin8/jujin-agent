package com.jujin.agent.abilities.support.dataops;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.agent.storage.port.DataCoveragePort.Coverage;
import com.jujin.agent.storage.port.DataCoveragePort.Dataset;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 四库布局（quote / reference / factor）的**覆盖度与新鲜度** —— agent 判断"数据够不够用"的唯一入口。
 *
 * <h2>为什么不做成"是否存在"的布尔</h2>
 * "有没有数据"几乎总是 true（表建好了、几行数据也算有）。真正要回答的是：
 * 覆盖到哪一天、多少标的、落后几个交易日 —— 这才是"能不能拿来下判断"的依据。
 *
 * <p>纯读、不花时间：模型可以随时先问一句再决定刷不刷。
 */
public final class DataCoverage {

    private static final Logger LOG = LoggerFactory.getLogger(DataCoverage.class);

    private final DataCoveragePort coverage;

    @Inject
    public DataCoverage(DataCoveragePort coverage) {
        this.coverage = coverage;
    }

    /** 人读的覆盖度报告（给模型直接看）。 */
    public String report() {
        var sb = new StringBuilder("数据覆盖度：\n");
        LocalDate today = MarketTime.today();

        // ── quote：行情 ──
        sb.append("\n【quote 行情】");
        var quote = coverage.coverage(Dataset.QUOTE);
        if (quote.empty()) {
            sb.append("**空**（还没采集过）—— 需要 refresh_data(kind=quote)\n");
        } else {
            sb.append(String.format("%d 只 / %d 根，最新 %s（落后 %d 个交易日）%n",
                quote.codes(), quote.rows(), quote.latest(),
                tradingDaysBehind(quote.latest(), today)));
        }
        sb.append("  本版行情写库/刷新只承诺 CN：HK/US 读取可用，但写库暂停"
            + "（refresh_data 传 HK/US 会直接失败，不是网络无数据）。\n");

        // ── fundamental：财报 ──
        sb.append("\n【fundamental 财报】");
        appendCount(sb, Dataset.FUNDAMENTAL, "报告期");

        // ── factor：因子 ──
        sb.append("\n【factor 因子/指标】");
        appendCount(sb, Dataset.FACTOR, "as_of");

        // ── event：新闻公告 ──
        sb.append("\n【event 新闻/公告】");
        appendCount(sb, Dataset.EVENT, "最新发布");

        // ── snapshot：快照 ──
        sb.append("\n【snapshot 估值/两融/板块】");
        appendCount(sb, Dataset.SNAPSHOT, "as_of");

        sb.append("\n提示：行情空/落后用 refresh_data(kind=quote)；"
            + "财报/事件/快照可分别用 refresh_data(kind=fundamental/event/snapshot) "
            + "（全市场较慢；event 后台跑，fundamental 建议传 codes）。"
            + "因子空用 recompute_factors / 预计算。行情落后会影响「因子/诊断/回测」，"
            + "优先补行情再重算因子，不要把缺数据说成「没有风险/没有消息」。");
        return sb.toString();
    }

    private void appendCount(StringBuilder sb, Dataset dataset, String dateLabel) {
        Coverage c = coverage.coverage(dataset);
        if (c.empty()) {
            sb.append("**空**\n");
        } else {
            sb.append(String.format("%d 只 / %d 行，%s %s%n", c.codes(), c.rows(), dateLabel, c.latest()));
        }
    }

    /** 落后几个交易日（用交易日历，不是自然日 —— 周一问"落后 2 天"会吓人）。 */
    static int tradingDaysBehind(LocalDate last, LocalDate today) {
        if (last == null || !last.isBefore(today)) return 0;
        // 左闭右闭 [last+1, today] —— 与 TradingCalendar 的区间计数同一口径
        return com.jujin.agent.config.TradingCalendar
            .tradingDaysBetween(last.plusDays(1), today);
    }
}
