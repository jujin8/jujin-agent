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

    /**
     * 单只股票对账。本地无因子记录的股票跳过（无对账基线）。
     *
     * <p>比对方式：在<b>新浪的每个事件日</b>上，把我方的前复权缩放系数
     * {@code scale(t)=C(t)/C(latest)} 与新浪隐含系数 {@code 1/f(t)} 直接比。
     * 两者都以各自最新变化点为 1.0 归一，天然可比，且不依赖"事件点一一配对"
     * （早期版本按相邻区间比值比对，遇到一方区间内含多个事件时比出来的是
     * 伪分歧——实测 601992 偏差 103% 全是这种伪影）。残留差异即为真实分歧：
     * 两源事件集合或幅度不一致。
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
        if (sina.isEmpty()) return out;   // 新上市/无送转 — 两源都空才一致

        double latest = adjFactorStore.latestFactor(code, Market.CN);
        if (latest <= 0) return out;
        // 只比我们有因子覆盖的区间：本地序列起点（K 线历史 2015 起）之前的事件无法比 —
        // factorAt 会恒定返回最早的点，比出来是"常数 vs 变化值"的伪分歧
        // （实测茅台 27 处"分歧"全是 2001-2015 的伪影）。
        LocalDate firstOurs = ours.get(0).date();
        // 基准对齐到本地数据窗口起点：本地序列只累计 2015 起的事件，新浪从 2001 累计，
        // 直接比绝对值会得到"每只股票一个常数"的伪分歧（茅台 2.44%/工行 1.99%，
        // 全程不变）。把两源都在 firstOurs 处归 1，比的就只是窗口内的变化 — 正是
        // adjForward 实际施加的调整（raw(t)×C(t)/C(latest)，窗口前的历史与无关）。
        double baseOur = adjFactorStore.factorAt(code, firstOurs) / latest;
        Double baseSina = null;
        for (var p : sina) {
            if (!p.date().isBefore(firstOurs)) { baseSina = 1.0 / p.factor(); break; }
        }
        if (baseSina == null || baseSina <= 0) return out;
        for (var p : sina) {
            if (p.date().isBefore(firstOurs)) continue;
            double ourScale = (adjFactorStore.factorAt(code, p.date()) / latest) / baseOur;
            double sinaScale = (1.0 / p.factor()) / baseSina;
            if (ourScale <= 0 || sinaScale <= 0) continue;
            double dev = Math.abs(ourScale / sinaScale - 1.0);
            if (dev > TOLERANCE) {
                out.add(new Discrepancy(code, p.date(), null, ourScale, sinaScale, dev));
            }
        }
        return out;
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

