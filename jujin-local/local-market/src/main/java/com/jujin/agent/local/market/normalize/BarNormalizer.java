package com.jujin.agent.local.market.normalize;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.CanonicalBar;
import com.jujin.agent.storage.model.KlinePeriod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/**
 * 行情归一化 —— 把各源的 bar 统一成 {@link CanonicalBar}（不复权真实价 / 手 / 万元）。
 *
 * <p>**唯一标准在代码里**：价格口径、成交量单位、成交额单位、币种都由
 * {@link SourceDescriptor} 声明；声明缺失或非 RAW 一律拒绝写库 ——
 * 未声明的源宁可少一份数据，也不能把未知单位写进"行情真相源"。
 */
public final class BarNormalizer {

    private static final Logger LOG = LoggerFactory.getLogger(BarNormalizer.class);

    private BarNormalizer() {}

    /**
     * 归一化并校验一批 bar。
     *
     * @throws IllegalArgumentException 价格口径非 RAW、单位/币种未声明、或任一 bar 非法
     */
    public static List<CanonicalBar> normalize(SourceDescriptor d, String code, Market market,
                                               KlinePeriod period, List<? extends KLineBar> bars,
                                               String source, Instant fetchedAt, LocalDate dataAsOf) {
        if (d == null) throw new IllegalArgumentException("缺少 SourceDescriptor，拒绝写库");
        if (d.priceAdjustment() != SourceDescriptor.PriceAdjustment.RAW) {
            throw new IllegalArgumentException("价格口径=" + d.priceAdjustment()
                + "，本版只允许不复权 RAW 写库");
        }
        if (d.volumeUnit() == null) throw new IllegalArgumentException("未声明 VolumeUnit，拒绝写库");
        if (d.amountUnit() == null) throw new IllegalArgumentException("未声明 AmountUnit，拒绝写库");
        if (d.currency() == null || d.currency().isBlank()) {
            throw new IllegalArgumentException("未声明 Currency，拒绝写库");
        }
        if (bars == null || bars.isEmpty()) return List.of();
        if (period == null) throw new IllegalArgumentException("缺少 K 线周期，拒绝写库");

        // 同日期去重（保留传入列表靠后的一条），再按日期升序落库。
        var byDate = new TreeMap<LocalDate, CanonicalBar>();
        int sharesFixed = 0, lotsFixed = 0, unconfirmed = 0;
        for (var b : bars) {
            if (b == null || b.date() == null) {
                throw new IllegalArgumentException("存在无日期的 bar，拒绝写库");
            }
            if (b.date().isAfter(MarketTime.today())) {
                // 未来日期 bar 丢弃而不是整批拒绝：TickFlow 的日历 +1 校准在收盘后可能产生
                // 明日 bar，KlineStore 的 sanitize 也按"逐根丢弃"处理，口径保持一致。
                continue;
            }
            BigDecimal open = requirePositive(b.open(), b.date(), "open");
            BigDecimal high = requirePositive(b.high(), b.date(), "high");
            BigDecimal low = requirePositive(b.low(), b.date(), "low");
            BigDecimal close = requirePositive(b.close(), b.date(), "close");
            if (high.compareTo(open.max(close).max(low)) < 0) {
                throw new IllegalArgumentException(b.date() + " high < max(open,close,low)，拒绝写库");
            }
            if (low.compareTo(open.min(close).min(high)) > 0) {
                throw new IllegalArgumentException(b.date() + " low > min(open,close,high)，拒绝写库");
            }
            if (b.volume() < 0) {
                throw new IllegalArgumentException(b.date() + " volume < 0，拒绝写库");
            }
            BigDecimal amount = b.amount();
            if (amount == null) amount = BigDecimal.ZERO;
            if (amount.signum() < 0) {
                throw new IllegalArgumentException(b.date() + " amount < 0，拒绝写库");
            }
            var actualUnit = resolveVolumeUnit(d, b, amount);
            if (actualUnit != d.volumeUnit()) {
                if (actualUnit == SourceDescriptor.VolumeUnit.SHARES) sharesFixed++;
                else lotsFixed++;
            } else if (amount.signum() > 0 && b.volume() > 0
                    && !isRecognizableRatio(d, b, amount)) {
                unconfirmed++;
            }
            long lots = actualUnit == SourceDescriptor.VolumeUnit.SHARES
                ? b.volume() / 100 : b.volume();
            BigDecimal wan = d.amountUnit() == SourceDescriptor.AmountUnit.YUAN
                ? amount.divide(BigDecimal.valueOf(10_000)) : amount;
            byDate.put(b.date(), new CanonicalBar(
                code, market, period, b.date(), open, high, low, close,
                lots, wan, d.currency(), source, fetchedAt, dataAsOf));
        }
        if (sharesFixed > 0) {
            // 上游把"股"当"手"返回（历史 688 行出现过）：按成交额反推是确定性纠正，不是猜测。
            LOG.warn("成交量单位校正（{} {}）：{} 根基成交额判为「股」，已 ÷100 归一为手",
                code, source, sharesFixed);
        }
        if (lotsFixed > 0) {
            LOG.warn("成交量单位校正（{} {}）：{} 根基成交额判为「手」，与声明 {} 不符，已按手写入",
                code, source, lotsFixed, d.volumeUnit());
        }
        if (unconfirmed > 0) {
            LOG.warn("成交量单位无法确认（{} {}）：{} 根 amt/(v×mid) 不在 1/100 量级带内，"
                    + "按声明 {} 保留；如有异常请核对源单位",
                code, source, unconfirmed, d.volumeUnit());
        }
        return List.copyOf(new ArrayList<>(byDate.values()));
    }

    /**
     * 用成交额反推成交量单位（确定性判定）：
     * {@code r = amount(元) / (volume × midPrice)}：
     * <ul>
     *   <li>{@code r ≈ 1} → 传入的是「股」</li>
     *   <li>{@code r ≈ 100} → 已经是「手」</li>
     * </ul>
     * 只在量、额、价都有效时判定；其它情况保持声明值（再交给调用方告警）。
     * 这不是邻域中位数式启发 —— 判据来自同一根 bar 的成交额，误差只来自均价近似。
     */
    private static SourceDescriptor.VolumeUnit resolveVolumeUnit(SourceDescriptor d, KLineBar b,
                                                                 BigDecimal amount) {
        double price = midPrice(b);
        if (b.volume() <= 0 || price <= 0 || amount.signum() <= 0) return d.volumeUnit();
        double amountYuan = d.amountUnit() == SourceDescriptor.AmountUnit.YUAN
            ? amount.doubleValue() : amount.doubleValue() * 10_000;
        double r = amountYuan / (b.volume() * price);
        if (r > 0.5 && r < 2.0) return SourceDescriptor.VolumeUnit.SHARES;
        if (r > 50 && r < 200) return SourceDescriptor.VolumeUnit.LOTS;
        return d.volumeUnit();
    }

    /** 该根 bar 的比例是否落在可识别的「股/手」量级带内（用于区分"确认过"与"无法确认"）。 */
    private static boolean isRecognizableRatio(SourceDescriptor d, KLineBar b, BigDecimal amount) {
        double price = midPrice(b);
        if (b.volume() <= 0 || price <= 0) return true;
        double amountYuan = d.amountUnit() == SourceDescriptor.AmountUnit.YUAN
            ? amount.doubleValue() : amount.doubleValue() * 10_000;
        double r = amountYuan / (b.volume() * price);
        return (r > 0.5 && r < 2.0) || (r > 50 && r < 200);
    }

    private static double midPrice(KLineBar b) {
        return (b.high().doubleValue() + b.low().doubleValue()) / 2.0;
    }

    /**
     * 派生数据（周/月线聚合等）—— 输入**已经是标准口径**（手/万元），只做校验与去重，
     * 不再做单位换算。派生来源写入 {@code source}，口径固定 RAW/LOTS/WAN/CNY。
     */
    public static List<CanonicalBar> normalizeDerived(String code, Market market, KlinePeriod period,
                                                      List<? extends KLineBar> bars, String source,
                                                      Instant fetchedAt, LocalDate dataAsOf) {
        var spec = new SourceDescriptor(source, SourceDescriptor.Mode.LIVE,
            SourceDescriptor.AsOfMode.NONE, SourceDescriptor.CostTier.FREE,
            java.util.Set.of(market), SourceDescriptor.PriceAdjustment.RAW,
            SourceDescriptor.VolumeUnit.LOTS, SourceDescriptor.AmountUnit.WAN,
            "CNY", null, "derived");
        return normalize(spec, code, market, period, bars, source, fetchedAt, dataAsOf);
    }

    private static BigDecimal requirePositive(BigDecimal v, LocalDate date, String field) {
        if (v == null || v.signum() <= 0) {
            throw new IllegalArgumentException(date + " " + field + " 必须 > 0，拒绝写库");
        }
        return v;
    }
}
