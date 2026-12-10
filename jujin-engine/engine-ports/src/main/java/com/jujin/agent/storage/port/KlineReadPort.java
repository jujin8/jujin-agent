package com.jujin.agent.storage.port;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * K 线读取端口 —— 只声明"读一段行情"所需的操作。
 *
 * <h2>为什么要有这一层</h2>
 * 在此之前，quant 的因子引擎与回测引擎只能 只能直接依赖 `local.storage.db.KlineStore`
 * —— 一个具体到 SQLite 表名的类。于是"读 K 线"这件事和"数据存在 quote.db.bars 里"
 * 被永久绑在了一起：换存储要改 14 个文件，而其中 13 个根本不关心表结构。
 *
 * <p>端口只放**消费方真正用到的**方法，不放实现的全部能力。写入、迁移、索引重建
 * 这些属于存储自身的职责，留在实现类里（{@code KlineStore implements KlineReadPort}）。
 *
 * <p>命名用 {@code *ReadPort} 而不是 {@code *Repository}：这里的语义是"读出什么"，
 * 不承诺存储形态（内存/文件/库皆可），也刻意不含任何写入。
 *
 * <p>本端口只负责**历史 bar**（区间、周期、复权、指数），不负责最新报价。
 * 最新行情快照是另一条生命周期（TTL、来源、实时 fallback），由 market 层的
 * {@code LatestQuotePort} 表达；不要把两者合成一个宽接口。
 */
public interface KlineReadPort {

    /** 日线区间 —— 绝大多数调用方只关心日线，不必每次都写出周期。 */
    default List<KLineBar> query(String code, Market market, LocalDate from, LocalDate to) {
        return query(code, market, KlinePeriod.DAILY, from, to);
    }

    /** 某周期的 K 线区间（前复权）。 */
    List<KLineBar> query(String code, Market market, KlinePeriod period,
                         LocalDate from, LocalDate to);

    /** 同上，但返回**未复权**真实价 —— 复权因子推导等场景要原始口径。 */
    List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                            LocalDate from, LocalDate to);

    /** 指数 K 线（与个股分开存储，指数不复权）。 */
    List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                              LocalDate from, LocalDate to);

    /** 最新一根的日期。 */
    Optional<LocalDate> latestDate(String code, Market market, KlinePeriod period);

    /**
     * 指数最新一根的日期（is_index=1 行集）。
     *
     * <p>默认返回 empty：实现若把指数与个股分开存储（本地 SQLite），必须覆写；
     * 消费方不能用个股 {@link #latestDate} 代表指数，否则指数有历史、个股没有时
     * 会误判成“本地无指数数据”。
     */
    default Optional<LocalDate> latestDateIndex(String code, Market market, KlinePeriod period) {
        return Optional.empty();
    }

    /** 最早一根的日期。 */
    Optional<LocalDate> earliestDate(String code, Market market, KlinePeriod period);

    /** 区间内的根数（覆盖度校验用）。 */
    long count(String code, Market market, KlinePeriod period);

    /** 行集总条数；默认复用 count，存储实现可覆盖为更轻的 COUNT 查询。 */
    default int recordCount(String code, Market market, KlinePeriod period) {
        return (int) Math.min(Integer.MAX_VALUE, count(code, market, period));
    }
}
