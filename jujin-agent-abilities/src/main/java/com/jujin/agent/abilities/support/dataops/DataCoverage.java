package com.jujin.agent.abilities.support.dataops;

import com.jujin.agent.data.StoragePaths;
import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.PublicDatabases;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 五个公开库的**覆盖度与新鲜度** —— agent 判断"数据够不够用"的唯一入口。
 *
 * <h2>为什么不做成"是否存在"的布尔</h2>
 * "有没有数据"几乎总是 true（表建好了、几行数据也算有）。真正要回答的是：
 * 覆盖到哪一天、多少标的、落后几个交易日 —— 这才是"能不能拿来下判断"的依据。
 *
 * <p>纯读、不花时间：模型可以随时先问一句再决定刷不刷。
 */
public final class DataCoverage {

    private static final Logger LOG = LoggerFactory.getLogger(DataCoverage.class);

    private final PublicDatabases dbs;

    @Inject
    public DataCoverage(PublicDatabases dbs) {
        this.dbs = dbs;
    }

    /** 人读的覆盖度报告（给模型直接看）。 */
    public String report() {
        var sb = new StringBuilder("数据覆盖度：\n");
        LocalDate today = LocalDate.now();

        // ── quote：行情 ──
        sb.append("\n【quote 行情】");
        try {
            var db = dbs.db(StoragePaths.DB_QUOTE);
            var row = db.query("SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, "
                    + "MAX(d) AS maxd, MIN(d) AS mind FROM bars WHERE period = 'D' AND is_index = 0")
                .one(com.jujin.freeway.db.Row.class).orElse(null);
            long codes = row == null ? 0 : row.longValue("codes");
            long n = row == null ? 0 : row.longValue("n");
            long maxd = row == null ? 0 : row.longValue("maxd");
            if (n == 0) {
                sb.append("**空**（还没采集过）—— 需要 refresh_data(kind=quote)\n");
            } else {
                LocalDate last = LocalDate.ofEpochDay(maxd);
                sb.append(String.format("%d 只 / %d 根，最新 %s（落后 %d 个交易日）%n",
                    codes, n, last, tradingDaysBehind(last, today)));
            }
        } catch (RuntimeException e) {
            sb.append("读取失败: ").append(e.getMessage()).append('\n');
        }

        // ── fundamental：财报 ──
        sb.append("\n【fundamental 财报】");
        appendCount(sb, StoragePaths.DB_FUNDAMENTAL,
            "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(report_date) AS d FROM fin_data",
            "报告期");

        // ── factor：因子 ──
        sb.append("\n【factor 因子/指标】");
        appendCount(sb, StoragePaths.DB_FACTOR,
            "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(as_of) AS d FROM precomputed_factors",
            "as_of");

        // ── event：新闻公告 ──
        sb.append("\n【event 新闻/公告】");
        appendCount(sb, StoragePaths.DB_EVENT,
            "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(as_of) AS d FROM news",
            "最新发布");

        // ── snapshot：快照 ──
        sb.append("\n【snapshot 估值/两融/板块】");
        appendCount(sb, StoragePaths.DB_SNAPSHOT,
            "SELECT COUNT(DISTINCT code) AS codes, COUNT(*) AS n, MAX(as_of) AS d FROM valuation",
            "as_of");

        sb.append("\n提示：只有一个库为空时，只需 refresh_data 那一类；"
            + "行情落后会影响「因子/诊断/回测」，优先补行情再重算因子。");
        return sb.toString();
    }

    private void appendCount(StringBuilder sb, String dbName, String sql, String dateLabel) {
        try {
            var row = dbs.db(dbName).query(sql).one(com.jujin.freeway.db.Row.class).orElse(null);
            long codes = row == null ? 0 : row.longValue("codes");
            long n = row == null ? 0 : row.longValue("n");
            String d = row == null ? null : row.string("d");
            if (n == 0) {
                sb.append("**空**\n");
            } else {
                sb.append(String.format("%d 只 / %d 行，%s %s%n", codes, n, dateLabel, d));
            }
        } catch (RuntimeException e) {
            sb.append("读取失败: ").append(e.getMessage()).append('\n');
        }
    }

    /** 落后几个交易日（用交易日历，不是自然日 —— 周一问"落后 2 天"会吓人）。 */
    static int tradingDaysBehind(LocalDate last, LocalDate today) {
        if (last == null || !last.isBefore(today)) return 0;
        int n = 0;
        for (LocalDate d = last.plusDays(1); d.isBefore(today.plusDays(1)); d = d.plusDays(1)) {
            if (com.jujin.agent.data.TradingCalendar.isTradingDay(d, com.jujin.agent.data.Market.CN)) n++;
        }
        return n;
    }
}
