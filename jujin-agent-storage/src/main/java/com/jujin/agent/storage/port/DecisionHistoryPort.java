package com.jujin.agent.storage.port;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 决策账本的**读**端口 —— "这位 PM 说过什么，后来怎样"。
 *
 * <p>为什么和 {@link AttributionPort} 分开：那个端口明确只暴露写（"分析师路径没有读账本的需要"）。
 * 现在需要读的**不是分析师**，而是"以某个 PM 的视角回看自己的判断史"—— 一个新的消费者，
 * 给它自己的端口，比往写端口上挂读方法干净。
 *
 * <p>回填字段（{@code retAtHorizon} 等）可能是空的：诊断当天不可能知道未来收益，
 * 回填由 {@code LedgerBackfill} 事后做。**空表示"还不到回填时机"，不表示"没赚钱"** ——
 * 调用方必须区分这两种情况，否则统计会把未回填的当成 0。
 */
public interface DecisionHistoryPort {

    /** 不指定 {@code limit} 时返回的条数（"看看最近怎么样"的默认口径）。 */
    int DEFAULT_ROWS = 50;

    /**
     * 单次读取的**硬上限**。
     *
     * <p>原来这里是 500 —— 那是按"展示一页"定的，却同时被统计拿去用了。
     * 两者要的东西根本不同：**展示要"最近几条"，统计要"全部"**。
     * 一次全市场跨年回测就能落下几千条决策，500 的窗口会让校准曲线
     * 静默地只反映最后一小段（而且随新数据滚动），看起来却像"全量拟合"。
     * 20,000 与回测落库的上限同量级，够装下一次多年全市场回测的全部决策。
     */
    int MAX_ROWS = 20_000;


    /**
     * 一条决策 + 它的回填结果。
     *
     * @param confidence   置信度，**0–1**（null = 没报）。库列里两种口径都存过
     *                     （诊断 0–100 / 回测曾写 0–1），由实现负责归一，消费方只认 0–1
     * @param retAtHorizon T+N 收益（null = 未回填）
     * @param mae          区间最大不利偏移（null = 未回填）
     */
    record DecisionRecord(LocalDate asOf, String market, String ticker, String style,
                          String strategy, String decision, int position, Double confidence,
                          Integer horizonDays, Double retAtHorizon, Double excessAtHorizon,
                          Double mae, Instant backfilledAt, String quality, Integer coverage) {

        /** 兼容旧构造：没有质量信息的历史记录按可用处理（旧调用/测试）。 */
        public DecisionRecord(LocalDate asOf, String market, String ticker, String style,
                              String strategy, String decision, int position, Double confidence,
                              Integer horizonDays, Double retAtHorizon, Double excessAtHorizon,
                              Double mae, Instant backfilledAt) {
            this(asOf, market, ticker, style, strategy, decision, position, confidence,
                horizonDays, retAtHorizon, excessAtHorizon, mae, backfilledAt, "OK", 7);
        }

        /** 质量合格（OK/PARTIAL）；方向胜率/收益只需要这一层。 */
        public boolean qualityUsable() {
            return "OK".equals(quality) || "PARTIAL".equals(quality);
        }

        /** 置信度可知（>0）；校准/平均置信度需要这一层。 */
        public boolean confidenceKnown() {
            return confidence != null && confidence > 0;
        }

        /**
         * 校准口径：质量合格且置信度可知。
         *
         * <p>方向胜率不要用它 —— {@code confidence=0} 表示"没有自评置信度"，
         * 不代表"没有方向结果"；用它会把可验证样本一起排除。
         */
        public boolean usableForStats() {
            return qualityUsable() && confidenceKnown();
        }

        public boolean backfilled() {
            return backfilledAt != null && retAtHorizon != null;
        }
    }

    /**
     * 最近的决策，按日期倒序。
     *
     * @param style  风格 id（null/空 = 不过滤 —— 看"全部"时不该假装只看一种风格）
     * @param source 来源：{@code diagnosis}（真实诊断，带 LLM 自评置信度）/
     *               {@code backtest}（回测重放，策略规则，无自评置信度）/ null = 全部
     * @param limit  最多几条（&lt;=0 用 {@link #DEFAULT_ROWS}；超过 {@link #MAX_ROWS} 按上限取）
     */
    List<DecisionRecord> recentDecisions(String accountId, String style, String source, int limit);
}
