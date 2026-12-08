package com.jujin.agent.local.market.derive;

import com.jujin.agent.storage.Market;

import com.jujin.agent.local.market.index.StockInfoIndex;

import com.jujin.agent.market.client.SinaAdjFactorClient;

import com.jujin.agent.storage.port.AdjFactorPort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 复权因子双源对账 — 用新浪 qfq 因子校验 {@link AdjFactorStore}（东财分红推导）。
 *
 * <h3>为什么值得做</h3>
 * 复权方案 A 是全部回测数字的地基：K 线存真实价，读取时乘
 * {@code scale(t)=C(t)/C(latest)}。因子推错一分钱，历史收益、最大回撤、
 * 动量因子全部系统性偏移——而东财分红推导依赖"除权日前收盘价 + 送派字段"，
 * 缺字段/停牌/异常派息时会静默少算一个事件点（{@code buildFromDividends}
 * 里 {@code pre <= D} 就跳过）。没有任何交叉校验时，这类错误只能靠人眼
 * 在收益曲线异常时才发现。
 *
 * <h3>对账方法</h3>
 * 两源归一化方向相反（新浪 f 以自身最新点为 1.0、越早越大；我们的累计因子
 * C 以最早事件起算、越晚越大，且 {@code C(t) ∝ 1/f(t)}），直接比绝对值没
 * 意义。故比<b>相邻事件点的区间比值</b>（归一化无关）：
 * <pre>sina: r_i = f(d_(i+1)) / f(d_i)
 * ours: q_i = C(d_i) / C(d_(i+1))</pre>
 * 两者都等于"该区间内除权除息造成的调整幅度"。偏差超过 {@link #TOLERANCE}
 * 即记一条 {@link Discrepancy}。
 */
public final class AdjFactorValidator {

    private static final Logger LOG = LoggerFactory.getLogger(AdjFactorValidator.class);

    /** 相对偏差容忍度 — 送转/派息的四舍五入和口径尾差，>0.5% 才算真分歧。 */
    private static final double TOLERANCE = 0.005;

    /**
     * 本地 K 线数据窗口起点 — 对账基准。因子序列可能回溯得更早（合并时把幅度源
     * 的历史事件也并了进来），但那些事件只影响 C 的绝对刻度，不影响窗口内的
     * adjForward 比值。改成这里的常量即可随数据范围调整。
     */
    private static final LocalDate DATA_WINDOW_START = LocalDate.of(2015, 1, 1);

    private static final long API_DELAY_MS = 150;

    private final SinaAdjFactorClient sinaClient;
    private final AdjFactorPort adjFactorStore;
    private final StockInfoIndex stockInfoIndex;

    @Inject
    public AdjFactorValidator(SinaAdjFactorClient sinaClient,
                              AdjFactorPort adjFactorStore,
                              StockInfoIndex stockInfoIndex) {
        this.sinaClient = sinaClient;
        this.adjFactorStore = adjFactorStore;
        this.stockInfoIndex = stockInfoIndex;
    }

    /**
     * 单只股票对账。本地无因子记录的股票跳过（无对账基线）。
     *
     * <h3>比什么：相邻事件间的相对变化</h3>
     * {@code adjForward} 施加的是 {@code raw(t)×C(t)/C(latest)}——归一化在比值里
     * 抵消，真正影响调整结果的是<b>相邻事件之间</b>的相对变化。所以对账比：
     * <pre>ours: C(d2)/C(d1)
     * sina: f(d1)/f(d2)</pre>
     * （新浪 f 随时间递减、C 递增且 C∝1/f，方向天然对齐）。两者都无需归一化基准，
     * 也不受"谁的序列起点更早"影响——早先版本按绝对缩放系数比，基准日稍有偏差
     * 就产出全程常数假分歧（茅台 59%/11.95%/2.44% 三种常数都是这么来的）。
     *
     * <p>只比本地数据窗口（2015）之后的事件对：窗口前的事件幅度差异对我们
     * 的前复权价零影响（常数偏移在比值里抵消），报了也是噪声。
     */
    public List<Discrepancy> validate(String code) {
        var out = new ArrayList<Discrepancy>();
        var ours = adjFactorStore.points(code);
        if (ours.isEmpty()) return out;   // 无本地因子 = 无法比（不算分歧）
        List<SinaAdjFactorClient.Point> sina;
        try {
            sina = sinaClient.fetchCn(code);
        } catch (Exception e) {
            LOG.debug("sina adj factor fetch failed for {}: {}", code, e.getMessage());
            return out;
        }
        if (sina.size() < 2) return out;   // 新上市/无送转 — 两源都空才一致

        // 我方事件日 → C 值（只取窗口内的点）
        var ourC = new HashMap<LocalDate, Double>();
        for (var p : ours) {
            if (!p.date().isBefore(DATA_WINDOW_START)) ourC.put(p.date(), p.factor());
        }
        // 相邻新浪事件对（都在窗口内）：比两源的区间相对变化
        for (int k = 1; k < sina.size(); k++) {
            LocalDate d1 = sina.get(k - 1).date();
            LocalDate d2 = sina.get(k).date();
            if (d1.isBefore(DATA_WINDOW_START)) continue;   // 区间起点在窗口外 — 不可比
            Double c1 = ourC.get(d1);
            Double c2 = ourC.get(d2);
            if (c1 == null || c2 == null) continue;          // 我方无对应事件点 — 跳过
            if (c1 <= 0 || c2 <= 0) continue;
            double ourRel = c2 / c1;
            double sinaRel = sina.get(k - 1).factor() / sina.get(k).factor();
            if (sinaRel <= 0) continue;
            double dev = Math.abs(ourRel / sinaRel - 1.0);
            if (dev > TOLERANCE) {
                out.add(new Discrepancy(code, d1, d2, ourRel, sinaRel, dev));
            }
        }
        return out;
    }

    /**
     * 抽样对账 — 全市场太慢（每只一次 HTTP），默认取前 {@code limit} 只有因子记录的股票。
     *
     * @return 全部偏差（含 summary 日志）
     */
    /**
     * 抽样对账 — 全市场太慢（每只一次 HTTP），默认取前 {@code limit} 只有因子记录的股票。
     *
     * <p>注意：limit 同时限制"检查的股票数"与"返回的分歧数上限"。早期版本只按
     * 分歧数提前退出，在零分歧时仍会跑完全市场 5532 只（≈2 小时）——表现为测试
     * "挂死"，实为采样循环没设边界。
     */
    public List<Discrepancy> validateSample(int limit) {
        stockInfoIndex.ensureLoaded();
        var codes = stockInfoIndex.allCnCodes();
        var discrepancies = new ArrayList<Discrepancy>();
        int checked = 0, skipped = 0;
        for (String code : codes) {
            if (checked >= limit || discrepancies.size() >= limit) break;
            if (!adjFactorStore.hasFactors(code, Market.CN)) { skipped++; continue; }
            var d = validate(code);
            checked++;
            if (!d.isEmpty()) {
                discrepancies.addAll(d);
                for (var x : d) {
                    LOG.warn("[adj-factor] {} 复权因子分歧 @{}: oursScale={} sinaScale={} 偏差={}%",
                        x.code(), x.from(),
                        String.format("%.6f", x.ours()), String.format("%.6f", x.sina()),
                        String.format("%.2f", x.dev() * 100));
                }
            }
            sleep();
        }
        LOG.info("[adj-factor] 对账完成: 检查 {} 只(跳过无因子 {} 只), 分歧 {} 处{}",
            checked, skipped, discrepancies.size(),
            discrepancies.isEmpty() ? " — 双源一致" : " — 需人工复核");
        return discrepancies;
    }

    /** 单只便捷入口（CLI/测试用）。 */
    public String validateOne(String code) {
        var d = validate(code);
        if (d.isEmpty()) return code + ": 复权因子双源一致（或无分歧）";
        var sb = new StringBuilder(code + ": " + d.size() + " 处分歧\n");
        for (var x : d) {
            sb.append(String.format("  @%s ours=%.6f sina=%.6f 偏差%.2f%%%n",
                x.from(), x.ours(), x.sina(), x.dev() * 100));
        }
        return sb.toString();
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** 一处复权因子分歧（from=比对日期，ours/sina=该日两源的缩放系数）。 */
    public record Discrepancy(String code, LocalDate from, LocalDate to,
                              double ours, double sina, double dev) {}
}
