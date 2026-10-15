package com.jujin.agent.data;

import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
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

    private static final long API_DELAY_MS = 150;

    private final SinaAdjFactorClient sinaClient;
    private final AdjFactorStore adjFactorStore;
    private final StockInfoIndex stockInfoIndex;

    @Inject
    public AdjFactorValidator(SinaAdjFactorClient sinaClient,
                              AdjFactorStore adjFactorStore,
                              StockInfoIndex stockInfoIndex) {
        this.sinaClient = sinaClient;
        this.adjFactorStore = adjFactorStore;
        this.stockInfoIndex = stockInfoIndex;
    }

    /** 单只股票对账。本地无因子记录的股票跳过（无对账基线）。 */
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
        if (sina.isEmpty()) return out;   // 新上市/无送转 — 两源都空才一致

        // 以我方事件点为准，逐对相邻比值对比（方向：老→新）
        for (int i = 0; i + 1 < ours.size(); i++) {
            LocalDate d0 = ours.get(i).date();
            LocalDate d1 = ours.get(i + 1).date();
            double q = ours.get(i).factor() / ours.get(i + 1).factor();
            Double r = sinaRatio(sina, d0, d1);
            if (r == null) continue;      // 新浪在该区间无事件点 — 无法比
            double dev = Math.abs(q / r - 1.0);
            if (dev > TOLERANCE) {
                out.add(new Discrepancy(code, d0, d1, q, r, dev));
            }
        }
        return out;
    }

    /** 同 {@link #sinaRatio}，包内可见供测试直接验证口径。 */
    static Double sinaRatioForTest(java.util.List<SinaAdjFactorClient.Point> sina,
                                   LocalDate d0, LocalDate d1) {
        return sinaRatio(sina, d0, d1);
    }

    /** 新浪源在 [d0, d1) 区间隐含的调整比值（取该区间最后一个点与之后第一个点）。 */
    private static Double sinaRatio(List<SinaAdjFactorClient.Point> sina,
                                    LocalDate d0, LocalDate d1) {
        Double f0 = null, f1 = null;
        for (var p : sina) {
            if (!p.date().isBefore(d0) && p.date().isBefore(d1)) f0 = p.factor();
            if (!p.date().isBefore(d1)) { f1 = p.factor(); break; }
        }
        if (f0 == null || f1 == null || f0 <= 0) return null;
        return f1 / f0;
    }

    /**
     * 抽样对账 — 全市场太慢（每只一次 HTTP），默认取前 {@code limit} 只有因子记录的股票。
     *
     * @return 全部偏差（含 summary 日志）
     */
    public List<Discrepancy> validateSample(int limit) {
        stockInfoIndex.ensureLoaded();
        var codes = stockInfoIndex.allCnCodes();
        var discrepancies = new ArrayList<Discrepancy>();
        int checked = 0, skipped = 0;
        for (String code : codes) {
            if (discrepancies.size() >= limit) break;
            if (!adjFactorStore.hasFactors(code, Market.CN)) { skipped++; continue; }
            var d = validate(code);
            checked++;
            if (!d.isEmpty()) {
                discrepancies.addAll(d);
                for (var x : d) {
                    LOG.warn("[adj-factor] {} 复权因子分歧 {}→{}: ours={} sina={} 偏差={}%",
                        x.code(), x.from(), x.to(),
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
            sb.append(String.format("  %s→%s ours=%.6f sina=%.6f 偏差%.2f%%%n",
                x.from(), x.to(), x.ours(), x.sina(), x.dev() * 100));
        }
        return sb.toString();
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** 一处复权因子分歧。 */
    public record Discrepancy(String code, LocalDate from, LocalDate to,
                              double ours, double sina, double dev) {}
}
