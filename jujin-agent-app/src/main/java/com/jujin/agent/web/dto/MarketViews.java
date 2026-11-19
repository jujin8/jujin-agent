package com.jujin.agent.web.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * 行情细节端点的响应 DTO —— 行情/K 线/自选/对比/组合/情绪/预警。
 *
 * <p>CN/US/HK 三个市场共用同一份形状：`Quote` 对应契约里的 `MarketQuote`，
 * `Bar` 对应 `KlineBar`。此前三家的序列化各写一遍（CN 在 `QuoteService`、
 * US/HK 在 handler 里），同一个"行情"在不同市场上字段名能漂移。
 *
 * <p>可空口径：行情字段是**源相关**的 —— 美股没有涨跌停、港股不一定给 PE。
 * null 表示"这个源没给"，不是 0。旧实现直接省略这些键；现在统一输出 null
 * （契约里标成 nullable），前端不再需要区分"键不存在"和"值为空"。
 */
public final class MarketViews {

    private MarketViews() {}

    // ── 行情 ────────────────────────────────────────────────

    /** 单只行情快照（对应契约 `MarketQuote`）。 */
    public record Quote(String code, String name, String market,
                        BigDecimal curPrice, BigDecimal lastClose, BigDecimal open,
                        BigDecimal high, BigDecimal low,
                        /** 只有成交量大于 0 才输出 —— 停牌/无成交与"成交量为 0"是两回事 */
                        Long volume,
                        BigDecimal amount, BigDecimal pe, BigDecimal peTtm, BigDecimal pb,
                        BigDecimal marketCap, BigDecimal eps,
                        BigDecimal high52w, BigDecimal low52w, BigDecimal changePct,
                        String source) {}

    /** 一根 K 线（对应契约 `KlineBar`）。 */
    public record Bar(String date, BigDecimal open, BigDecimal high, BigDecimal low,
                      BigDecimal close, long volume, BigDecimal amount) {}

    /** `GET /api/watchlist/{market}` —— 自选代码（不是行情）。 */
    public record WatchlistView(String market, List<String> stocks) {}

    /** `POST /api/watchlist/{market}` —— 保存后回写条数。 */
    public record WatchlistSaved(int saved) {}

    // ── 自选概览 / 情绪 ─────────────────────────────────────

    /** `GET /api/watchlist/overview/{market}`：自选股的价格 + 最近判断。 */
    public record WatchlistOverview(String market, int count, List<OverviewRow> stocks) {}

    /**
     * 一只自选股的概览行。
     *
     * <p>`error` 非空时其余行情/判断字段为 null —— 单只取数失败不该拖垮整页。
     */
    public record OverviewRow(String code, String name, BigDecimal price,
                              BigDecimal changePct, BigDecimal pe, BigDecimal peTtm,
                              String lastDecision, String lastDate, String error) {}

    /** `GET /api/sentiment/{market}`：自选股最近判断的多空温度。 */
    public record Sentiment(String market, int total, int bullish, int bearish, int neutral,
                            String temperature, String bullRatio) {}

    // ── 对比 ────────────────────────────────────────────────

    /** `GET /api/compare`：多只票的同一口径判断。 */
    public record Compare(List<CompareRow> stocks) {}

    /** 对比行；`error` 非空表示这只票诊断失败（其余数值为 null）。 */
    public record CompareRow(String code, String name, String decision,
                             BigDecimal confidence, BigDecimal calibratedConfidence,
                             Boolean calibrationApplied, BigDecimal position, String error) {}

    // ── 组合 ────────────────────────────────────────────────

    /**
     * `GET /api/portfolio`：虚拟组合当前状态。
     *
     * <p>金额用字符串输出（`cash`/`pnl`/`pnlPct`）—— 它们是展示口径（两位小数、带正号），
     * 不是用于再计算的原始数值。
     */
    public record PortfolioState(String cash, List<Holding> holdings, int trades,
                                 String pnl, String pnlPct) {}

    /** 一条持仓。 */
    public record Holding(String code, String name, int shares, String costBasis) {}

    /** `POST /api/portfolio/execute`：这次诊断被执行的结论与剩余现金。 */
    public record PortfolioExecute(String trade, String cash) {}

    // ── 预警 ────────────────────────────────────────────────

    public record AlertAdded(String added, String target) {}

    public record AlertRemoved(String removed) {}
}
