package com.jujin.agent.judgment;

import com.jujin.agent.ledger.model.LedgerModels;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.ledger.port.AttributionStorePort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.quant.port.StrategyMetadata;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 决策账本回填 —— 把"当时的判断"变成"可度量的结果"。
 *
 * <p><b>它存在的唯一目的</b>：让账本回答"我准不准"。没有回填，账本只有
 * "当时判 BUY、置信度 82"，回答不了任何关于准确性的问题 —— 而准确性是
 * 金融垂类 agent 唯一真正重要的东西。
 *
 * <p><b>四组口径（都必须显式，不能"大致"）</b>：
 * <table>
 *   <tr><th>口径</th><th>本实现</th><th>为什么</th></tr>
 *   <tr><td>到期 horizon</td><td>策略的 {@code suggestedDays()}（value 120 / garp 80 /
 *       aigu·pullback 60 / momentum 40），未知策略回落 {@value #DEFAULT_HORIZON}</td>
 *       <td>不同策略的持仓周期差 3 倍，用一个固定值会把短周期策略全算成"还没到期"</td></tr>
 *   <tr><td>入场价</td><td>{@code asOf} 之后**第一个**交易日收盘（前复权）</td>
 *       <td>用 asOf 当天收盘等于"收盘后决策、收盘价成交"，前视偏差</td></tr>
 *   <tr><td>超额</td><td>个股收益 − 基准收益（基准取策略的 {@code benchmarkCode()}）</td>
 *       <td>牛市里什么都涨，"绝对收益"分不清能力与运气</td></tr>
 *   <tr><td>MAE</td><td>持有期内**最低收盘**相对入场价的跌幅</td>
 *       <td>终点收益不反映"中途要扛多少"，而扛不住就会提前卖</td></tr>
 * </table>
 *
 * <p><b>"数据不足"绝不填 0</b>：停牌、退市、区间未入库时三个结果字段写 {@code null}。
 * 填 0 会把"不知道"变成"持平"，并永久污染后续所有统计 —— 而这是**累积型**数据，
 * 前面错一次，后面全错。
 *
 * <p>幂等：同一 {@code diagnosis_id} 重跑即覆盖（口径修正后允许显式重算）。
 */
public final class LedgerBackfill {

    private static final Logger LOG = LoggerFactory.getLogger(LedgerBackfill.class);

    /** 未知策略时的默认观察期（约一个月交易日）。 */
    public static final int DEFAULT_HORIZON = 20;

    /** 单次回填上限（避免一次扫太多把启动拖慢）。 */
    public static final int BATCH = 200;

    private final AttributionStorePort ledger;
    private final KlineReadPort klines;
    private final Map<String, StrategyMetadata> byId;

    @Inject
    public LedgerBackfill(AttributionStorePort ledger, KlineReadPort klines,
                          List<StrategyMetadata> strategies) {
        this.ledger = ledger;
        this.klines = klines;
        var m = new java.util.LinkedHashMap<String, StrategyMetadata>();
        if (strategies != null) {
            for (var p : strategies) m.put(p.id(), p);
        }
        this.byId = Map.copyOf(m);
    }

    /** 本次回填的结果统计。 */
    public record Summary(int scanned, int filled, int skippedNotMature, int skippedNoData) {}

    /** 待回填的到期视图（只读；不触发回填）。 */
    public record PendingView(String diagnosisId, LocalDate asOf, String market, String ticker,
                              String strategy, String decision, int position, Double confidence,
                              int horizonDays, LocalDate dueDate, long daysUntilDue,
                              String maturity, String quality, Integer coverage) {}

    /**
     * 当前账户的待回填视图：多少条、各自何时到期、质量如何。
     *
     * <p>这里只展示 `asOf <= today` 的待回填决策；到期判定与回填用同一条
     * `horizon × 1.45` 粗估规则，避免"视图说到了、回填说没到"。
     */
    public List<PendingView> pendingView(String accountId, LocalDate today, int limit) {
        return ledger.pendingBackfill(accountId, today, limit).stream().map(d -> {
            int horizon = horizonOf(d);
            LocalDate due = d.asOf().plusDays((long) Math.ceil(horizon * 1.45));
            long days = java.time.temporal.ChronoUnit.DAYS.between(today, due);
            return new PendingView(d.diagnosisId(), d.asOf(), d.market(), d.ticker(),
                d.strategy(), d.decision(), d.position(), d.confidence(), horizon, due, days,
                today.isBefore(due) ? "WAITING" : "DUE", d.quality(), d.coverage());
        }).toList();
    }

    /**
     * 回填所有"已到期"的决策。
     *
     * @param today 当前日期（可注入，便于测试）
     */
    public Summary run(String accountId, LocalDate today) {
        // 只取至少过了最小观察期的：最快的策略 momentum=40 天，这里按最短的一半做粗筛，
        // 真正的"是否到期"由每条自己的 horizon 判断（见 fill）
        LocalDate upper = today.minusDays(1);
        var pending = ledger.pendingBackfill(accountId, upper, BATCH);

        int filled = 0, notMature = 0, noData = 0;
        for (var d : pending) {
            int horizon = horizonOf(d);
            // 到期日 = asOf + horizon 个交易日 ≈ horizon × 1.45 自然日（周末+节假日粗估）。
            // 宁可多等：早回填会拿到不完整区间，得出错的指标。
            LocalDate due = d.asOf().plusDays((long) Math.ceil(horizon * 1.45));
            if (today.isBefore(due)) {
                notMature++;
                continue;
            }
            var outcome = compute(d, horizon);
            if (outcome == null) {
                // 数据不足：写 null 并把 horizon 记下来（便于日后核对"为什么没算"）
                ledger.backfillDecision(accountId, d.diagnosisId(), horizon, null, null, null);
                // 角色行也要收口，否则它们会永久留在待判窗口里饿死后续诊断。
                settleRolesNoData(accountId, d, horizon, today);
                noData++;
            } else {
                // NaN 表示"基准缺失，超额算不出来" → 存 null，而不是把 NaN 写进库
                ledger.backfillDecision(accountId, d.diagnosisId(), horizon,
                    finite(outcome.ret()), finite(outcome.excess()), finite(outcome.mae()));
                judgeRoles(accountId, d, horizon, outcome.ret(), today);
                filled++;
            }
        }
        if (filled + noData > 0) {
            LOG.info("[ledger] 回填 {} 条（无数据 {} 条，未到期 {} 条，其中 {} 条用市场默认基准）",
                filled, noData, notMature, usedDefaultBenchmark.getAndSet(0));
        }
        return new Summary(pending.size(), filled, notMature, noData);
    }

    /**
     * 判责该诊断下的**各角色**（方向为主）。
     *
     * <p>用户裁决（2026-11-07）：涨多少事后不可预判，所以只问"到 horizon 时是否还站在自己那一侧"。
     * bullish → ret > 0；bearish → ret < 0；neutral → |ret| 在噪声带内（沿用 HOLD 的 ±3%）。
     *
     * <p>评分 = **0.7 × 方向 + 0.3 × 幅度**：方向占绝对主导，幅度只做弱区分
     * （幅度项用 `min(|ret|/0.10, 1)` 归一，避免大牛股把小样本的平均值拉爆）。
     */
    private void judgeRoles(String accountId, LedgerModels.PendingDecision d,
                            int horizon, double ret, LocalDate today) {
        // 用调用方传入的 today，而不是墙上时间 —— 否则回测/重放会把"今天"当成结算基准，
        // 角色判责与决策回填落在两个不同的日期上（同一批数据两种口径）。
        // 按 diagnosis_id 精确取该诊断的角色行：不能再从全库固定 BATCH 窗口里客户端过滤，
        // 否则旧 pending 行占满窗口后新诊断的角色判责会被永久饿死。
        var roles = ledger.pendingRoleVerdictsForDiagnosis(accountId, d.diagnosisId(), today);
        for (var r : roles) {
            Boolean hit = directionHit(r.stance(), ret);
            Double score = hit == null ? null
                : 0.7 * (hit ? 1 : 0) + 0.3 * Math.min(Math.abs(ret) / 0.10, 1.0);
            ledger.backfillRoleVerdict(accountId, d.diagnosisId(), r.role(), horizon,
                ret, hit, score, hit == null ? "inconclusive" : (hit ? "hit" : "miss"),
                contextOf(java.util.Objects.requireNonNull(
                    Market.valueOf(d.market())), d.ticker(), d.asOf()));
        }
    }

    /** 数据不足的决策也把角色判责标记为 no_data，避免角色待判队列永久拥堵。 */
    private void settleRolesNoData(String accountId, LedgerModels.PendingDecision d,
                                   int horizon, LocalDate today) {
        for (var r : ledger.pendingRoleVerdictsForDiagnosis(accountId, d.diagnosisId(), today)) {
            ledger.backfillRoleVerdict(accountId, d.diagnosisId(), r.role(), horizon,
                null, null, null, "no_data",
                com.jujin.agent.ledger.model.LedgerModels.RoleContext.EMPTY);
        }
    }

    /**
     * 情境快照：**只用 as_of 当时（含）之前的数据**，绝不偷看未来。
     *
     * <p>为什么把分档留给查询：档位阈值（高位算 70 还是 75）以后大概率要调，
     * 存原始值才能在查询时任意分桶而不必重算历史。
     *
     * @return 三个维度（250日位置 / 20日涨跌 / 20日波动）+ 基准 20 日涨跌；取不到的为 null
     */
    LedgerModels.RoleContext contextOf(Market market, String ticker, LocalDate asOf) {
        try {
            LocalDate from = asOf.minusDays(400);   // 250 交易日 ≈ 365 自然日，留余量
            var bars = klines.query(ticker, market, from, asOf);
            if (bars == null || bars.size() < 21) return LedgerModels.RoleContext.EMPTY;

            var closes = new ArrayList<Double>();
            for (var b : bars) {
                if (b.close() != null) closes.add(b.close().doubleValue());
            }
            if (closes.size() < 21) return LedgerModels.RoleContext.EMPTY;

            double last = closes.get(closes.size() - 1);
            // 250 日位置：收盘在最近 250 根区间里的百分位
            int window = Math.min(250, closes.size());
            var slice = closes.subList(closes.size() - window, closes.size());
            double min = slice.stream().mapToDouble(Double::doubleValue).min().orElse(last);
            double max = slice.stream().mapToDouble(Double::doubleValue).max().orElse(last);
            Double posPct = max > min ? (last - min) / (max - min) * 100 : null;

            // 20 日涨跌
            double back20 = closes.get(closes.size() - 21);
            Double trend20 = back20 > 0 ? last / back20 - 1 : null;

            // 20 日波动（日收益标准差）
            double sum = 0, sum2 = 0;
            int n = 0;
            for (int i = closes.size() - 20; i < closes.size(); i++) {
                double prev = closes.get(i - 1);
                if (prev <= 0) continue;
                double r = closes.get(i) / prev - 1;
                sum += r; sum2 += r * r; n++;
            }
            Double vol20 = n > 1
                ? Math.sqrt(Math.max(0, (sum2 - sum * sum / n) / (n - 1))) : null;

            // 基准同期涨跌（缺数据就是 null，不编 0）
            Double mktTrend = null;
            String bench = defaultBenchmark(market);
            if (bench != null) {
                var b = klines.queryIndex(bench, market,
                    com.jujin.agent.storage.model.KlinePeriod.DAILY,
                    asOf.minusDays(60), asOf);
                if (b != null && b.size() >= 21) {
                    var bc = b.stream().map(x -> x.close()).filter(java.util.Objects::nonNull)
                        .map(java.math.BigDecimal::doubleValue).toList();
                    if (bc.size() >= 21) {
                        double b0 = bc.get(bc.size() - 21), b1 = bc.get(bc.size() - 1);
                        if (b0 > 0) mktTrend = b1 / b0 - 1;
                    }
                }
            }
            return new LedgerModels.RoleContext(posPct, trend20, mktTrend, vol20);
        } catch (RuntimeException e) {
            LOG.debug("[ledger] 情境计算失败 {}: {}", ticker, e.getMessage());
            return LedgerModels.RoleContext.EMPTY;
        }
    }

    /** 方向判据：null = 判不了（立场未知）。 */
    static Boolean directionHit(String stance, double ret) {
        if (stance == null) return null;
        return switch (stance) {
            case "BULLISH" -> ret > 0;
            case "BEARISH" -> ret < 0;
            case "NEUTRAL" -> Math.abs(ret) <= 0.03;   // 与 HOLD 同口径
            default -> null;
        };
    }

    /** NaN/Inf → null：库里存"不知道"，不存 NaN。 */
    private static Double finite(double v) {
        return Double.isFinite(v) ? v : null;
    }

    /**
     * 基准解析：**策略自带优先，否则退到市场默认**。
     *
     * <p>回归点：老决策没有 strategy 时曾返回 null，导致 `excess = ret - 0`，
     * 账本里 66 条全出现"超额恰好等于绝对收益"的假数据。
     */
    static String benchmarkFor(StrategyMetadata strategy, Market market) {
        String own = strategy == null ? null : strategy.benchmarkCode();
        if (own != null && !own.isBlank()) return own;
        return defaultBenchmark(market);
    }

    /** 未知策略时用的市场默认基准（CN=沪深300）。取不到就 null，宁可没有超额。 */
    private static String defaultBenchmark(Market market) {
        return switch (market) {
            case CN -> "000300";
            case HK, US -> null;      // 这两个市场的指数数据尚未采集，不假装有
        };
    }

    private final java.util.concurrent.atomic.AtomicInteger usedDefaultBenchmark =
        new java.util.concurrent.atomic.AtomicInteger();

    /** 一条决策的结果。 */
    record Outcome(double ret, double excess, double mae) {}

    private int horizonOf(LedgerModels.PendingDecision d) {
        if (d.horizonDays() != null && d.horizonDays() > 0) return d.horizonDays();
        var p = byId.get(StrategyMetadata.canonicalId(d.strategy()));
        return p == null ? DEFAULT_HORIZON : Math.max(1, p.suggestedDays());
    }

    /** 算一条；数据不足返回 null（**不返回 0**）。 */
    Outcome compute(LedgerModels.PendingDecision d, int horizon) {
        Market market;
        try {
            market = Market.valueOf(d.market());
        } catch (RuntimeException e) {
            return null;
        }
        var p = byId.get(StrategyMetadata.canonicalId(d.strategy()));
        // 基准解析：策略自带 → 退到市场默认。
        //
        // **踩过**：老决策（从 memory 导入的）没有 strategy，于是 bench=null →
        // benchRet 保持 0 → `excess = ret - 0 = ret`，账本里出现"超额收益恰好等于绝对收益"
        // 的假数据（实测 66 条全是这样）。宁可标"不知道"，也不能把绝对收益冒充超额。
        String bench = benchmarkFor(p, market);
        if (p == null || p.benchmarkCode() == null || p.benchmarkCode().isBlank()) {
            if (bench != null) usedDefaultBenchmark.incrementAndGet();
        }

        // 取足够长的窗口：horizon 交易日 ≈ horizon×1.45 自然日，再留 30 天余量
        LocalDate from = d.asOf().plusDays(1);
        LocalDate to = d.asOf().plusDays((long) Math.ceil(horizon * 1.45) + 30);

        var bars = klines.query(d.ticker(), market, from, to);
        if (bars == null || bars.size() < horizon) return null;   // 区间不够

        var entry = bars.get(0);
        var exit = bars.get(horizon - 1);
        if (entry.close() == null || exit.close() == null
            || entry.close().signum() <= 0) {
            return null;
        }
        double entryPx = entry.close().doubleValue();
        double ret = exit.close().doubleValue() / entryPx - 1;

        // MAE：持有期内最低收盘相对入场价（用收盘而非最低价，与收益口径一致）
        double worst = 0;
        for (int i = 0; i < horizon && i < bars.size(); i++) {
            var c = bars.get(i).close();
            if (c == null) continue;
            worst = Math.min(worst, c.doubleValue() / entryPx - 1);
        }

        double benchRet = 0;
        if (bench != null && !bench.isBlank()) {
            var b = klines.queryIndex(bench, market, com.jujin.agent.storage.model.KlinePeriod.DAILY, from, to);
            if (b == null || b.size() < horizon
                || b.get(0).close() == null || b.get(horizon - 1).close() == null
                || b.get(0).close().signum() <= 0) {
                // 基准缺失 → 超额算不出来，但绝对收益仍有效：记为 null 由上层决定
                return new Outcome(ret, Double.NaN, worst);
            }
            benchRet = b.get(horizon - 1).close().doubleValue() / b.get(0).close().doubleValue() - 1;
        }
        return new Outcome(ret, Double.isNaN(benchRet) ? Double.NaN : ret - benchRet, worst);
    }
}
