package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 每日全市场快照 + 市场上下文的读写端口 —— 回测预计算的横截面来源。
 *
 * <p>读一跑就整区间预加载（{@code getAllChunkMatrices}），写是预计算产物回填。
 * 它把"回测引擎需要的横截面"与 {@code daily_universe}/{@code bars}/{@code market_context}
 * 三张表的拼接细节隔开。
 */
public interface MarketSnapshotPort {

    /** 某日快照（code → 行）。 */
    Optional<Map<String, SnapshotRow>> getDailyChunk(LocalDate asOf);

    /** 某日快照的并行数组形态（回测热路径主源）。 */
    Optional<SnapshotMatrix> getDailyChunkMatrix(LocalDate asOf);

    /** 区间内每日快照矩阵（一次预加载）。 */
    Map<LocalDate, SnapshotMatrix> getAllChunkMatrices(LocalDate from, LocalDate to);

    /** 某日市场上下文。 */
    Optional<MarketContextRow> getMarketContext(LocalDate asOf);

    /** 区间内每日市场上下文。 */
    Map<LocalDate, MarketContextRow> getAllMarketContexts(LocalDate from, LocalDate to);

    /** 写入某日宇宙标记。 */
    void upsertDailyChunk(LocalDate asOf, List<SnapshotRow> rows);

    /** 写入某日市场上下文。 */
    void upsertMarketContext(MarketContextRow ctx);

    /** 批量写入市场上下文。 */
    void upsertMarketContextBatch(List<MarketContextRow> rows);
}
