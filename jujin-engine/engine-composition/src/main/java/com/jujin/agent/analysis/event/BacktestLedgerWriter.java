package com.jujin.agent.analysis.event;

import com.jujin.agent.ledger.model.LedgerModels;

import com.jujin.agent.storage.port.Decision;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.ledger.port.AttributionStorePort;
import com.jujin.agent.quant.backtest.BacktestEvents;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 回测 → 决策账本：把**每日每票的成交判断**写进 {@code decision_ledger}，
 * 之后由 {@code LedgerBackfill} 用历史 K 线回填收益。
 *
 * <h2>为什么挂在事件总线而不是改回测引擎</h2>
 * 引擎在 quant 模块，按包依赖规则**不能依赖 data.db**。回测已经通过
 * {@link BacktestEvents.OrderExecuted} 把每日成交广播出来了，在这里接一笔即可 ——
 * 引擎一行不改，依赖方向也不动。
 *
 * <h2>记什么、不记什么</h2>
 * <ul>
 *   <li>{@code Enter} / 加仓 → {@code BUY}；{@code Exit} / 减仓 → {@code SELL}；</li>
 *   <li><b>不记 HOLD</b>：没有订单就没有可证伪的方向，写进来只会稀释统计；</li>
 *   <li><b>confidence 留空</b>：回测决策来自策略规则，**没有 LLM 自评置信度**。
 *       硬塞一个分数会给校准埋雷（拿两种完全不同的东西拟合同一条曲线）；
 *       它照样能算胜率和收益，只是不参与置信度校准。</li>
 *   <li>{@code source='backtest'}：与真实诊断分开，PM 校准默认只看 diagnosis。</li>
 * </ul>
 */
public final class BacktestLedgerWriter {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestLedgerWriter.class);

    /** 单次回测最多写多少条 —— 防止超长回测把账户库写爆。 */
    public static final int MAX_ROWS_PER_RUN = 20_000;

    private final AttributionStorePort ledger;
    /** runId → 策略 id（{@code OrderExecuted} 里没有策略字段）。 */
    private final Map<String, String> strategyOfRun = new ConcurrentHashMap<>();
    /** runId → 已写条数（用于限额）。 */
    private final Map<String, Integer> writtenOfRun = new ConcurrentHashMap<>();
    private final Map<String, List<String>> pendingIds = new ConcurrentHashMap<>();

    @Inject
    public BacktestLedgerWriter(AttributionStorePort ledger) {
        this.ledger = ledger;
    }

    /** 回测开始：记住这轮用哪个策略（后续订单要靠它标 style/strategy）。 */
    public void onStarted(String runId, String strategyId) {
        strategyOfRun.put(runId, strategyId);
        writtenOfRun.put(runId, 0);
    }

    /**
     * 当日成交：映射成决策写进账本。
     *
     * <p>只写**成交了的**订单：未成交（停牌/涨跌停）说明这一判断没有兑现成动作，
     * 拿它去算"准不准"会把执行约束算成判断错误。
     */
    public void onOrdersExecuted(String accountId, String runId, LocalDate date,
                                 List<Order> orders) {
        onOrdersExecuted(accountId, runId, date, orders, Map.of());
    }

    /**
     * @param scores 当日选股分数（标的 → 该策略口径综合分 0–100）；缺了就写 null
     */
    public void onOrdersExecuted(String accountId, String runId, LocalDate date,
                                 List<Order> orders, Map<String, Double> scores) {
        if (orders == null || orders.isEmpty()) return;
        String strategy = strategyOfRun.getOrDefault(runId, "");
        int written = writtenOfRun.getOrDefault(runId, 0);
        if (written >= MAX_ROWS_PER_RUN) {
            if (written == MAX_ROWS_PER_RUN) {
                LOG.warn("回测 {} 已写满 {} 条决策，后续不再写（防止账户库被超长回测撑爆）",
                    runId, MAX_ROWS_PER_RUN);
                writtenOfRun.put(runId, written + 1);
            }
            return;
        }
        var batch = new ArrayList<LedgerModels.RecordedDecision>();
        for (var o : orders) {
            var action = actionOf(o);
            if (action == null) continue;                 // HOLD/未知不记
            int pos = (int) Math.round(targetWeightPct(o));
            // diagnosisId 稳定拼法：同一回测同一天同一票重跑即覆盖，不堆重复行
            String id = "bt:" + runId + ":" + date + ":" + codeOf(o);
            // **confidence = 策略综合分归一化**（0–100 → 0–1）。
            // 它是"策略有多确信"，不是 PM 的自评 —— 所以 source=backtest 与 diagnosis 分开，
            // 校准时各算各的曲线。分数缺失（非评分信号源）就写 null，绝不补一个假值。
            // **按列契约写 0–100**（与诊断侧一致）。读侧统一归一到 0–1，见
            // AttributionStore.normalizeConfidence —— 列里两种口径并存过，别再添第三种。
            Double raw = scores == null ? null : scores.get(codeOf(o));
            Double confidence = raw == null ? null : Math.max(0.0, Math.min(100.0, raw));
            batch.add(new LedgerModels.RecordedDecision(id,
                new Decision(date, "CN", codeOf(o), strategy, strategy, action, pos, confidence)));
        }
        if (batch.isEmpty()) return;
        try {
            ledger.recordDecisions(accountId, "backtest", batch);
            writtenOfRun.put(runId, written + batch.size());
            pendingIds.computeIfAbsent(runId, k -> new ArrayList<>())
                .addAll(batch.stream().map(LedgerModels.RecordedDecision::diagnosisId).toList());
        } catch (RuntimeException e) {
            LOG.warn("回测决策落库失败 run={}: {}", runId, e.getMessage());
        }
    }

    /** 回测结束：清掉这轮的内存状态（数据已经落盘，不需要留着）。 */
    public int finish(String runId) {
        strategyOfRun.remove(runId);
        var n = writtenOfRun.remove(runId);
        pendingIds.remove(runId);
        return n == null ? 0 : n;
    }

    /** 这一轮写了多少条（观测/测试用）。 */
    public int written(String runId) {
        return writtenOfRun.getOrDefault(runId, 0);
    }

    private static String actionOf(Order o) {
        return switch (o) {
            case Order.Enter e -> "BUY";
            case Order.Exit e -> "SELL";
            case Order.Adjust a -> switch (a.type()) {
                case ADD -> "BUY";
                case REDUCE -> "SELL";
            };
        };
    }

    private static String codeOf(Order o) {
        return switch (o) {
            case Order.Enter e -> e.code();
            case Order.Exit e -> e.code();
            case Order.Adjust a -> a.code();
        };
    }

    /** 目标仓位百分比；订单里没有权重（由组合层算股数），记 0 表示"方向已知、仓位未知"。 */
    private static double targetWeightPct(Order o) {
        return switch (o) {
            case Order.Adjust a -> Math.abs(a.deltaRatio()) * 100;
            default -> 0;
        };
    }
}
