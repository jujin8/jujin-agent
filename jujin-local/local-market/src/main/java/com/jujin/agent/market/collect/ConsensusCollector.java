package com.jujin.agent.market.collect;

import com.jujin.agent.storage.db.ConsensusCache;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.ConsensusWritePort;

import com.jujin.agent.market.index.StockInfoIndex;

import com.jujin.agent.market.client.SignalDataClient;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import com.jujin.agent.storage.port.ConsensusRecord;

/**
 * 全市场一致预期采集 — 把东财盈利预测（机构一致预期 EPS / 前瞻 PE / PEG）
 * 按日沉淀到 {@link ConsensusCache}，形成可回溯的预期时序。
 *
 * <h3>为什么需要按日连续采集</h3>
 * 一致预期的价值一半在"水平"（当期 EPS 预测、PEG），另一半在"变化"
 * （预期修正：20/60 日内 EPS 预测的调整方向与幅度）。后者只有当日序列
 * 连续才成立——单次快照只能算水平类因子。上游（东财 ProfitForecast）
 * 只给当前预测，历史修正只能靠自己每日积累，这是本类的存在理由。
 *
 * <h3>采集节奏</h3>
 * 盈利预测调整以周/月为周期（跟随研报发布），按日采集收益递减而请求量
 * 线性上升。故 {@link #collectStale(int)} 跳过 {@code staleDays} 内已采过的
 * 股票，默认按周补采；首次由 DataBackfillService 的 consensus 阶段全量拉齐。
 *
 * <p>线程安全：无共享可变状态，可被调度器/回填/API 并发调用（写侧由
 * {@link ConsensusCache} 单线程执行器串行化）。
 */
public final class ConsensusCollector {

    private static final Logger LOG = LoggerFactory.getLogger(ConsensusCollector.class);

    /** 与东财盈利预测页同源的限流器（SignalDataClient 走 push2/emweb，错峰请求）。 */
    private static final long API_DELAY_MS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 8;

    private final SignalDataClient client;
    private final StockInfoIndex stockInfoIndex;
    private final ConsensusPort consensusReader;
    private final ConsensusWritePort consensusWriter;

    /** 兼容旧构造：同一个 ConsensusCache 同时承担读写。 */
    public ConsensusCollector(SignalDataClient client, StockInfoIndex stockInfoIndex,
                              ConsensusCache cache) {
        this(client, stockInfoIndex, cache, cache);
    }

    @Inject
    public ConsensusCollector(SignalDataClient client, StockInfoIndex stockInfoIndex,
                              ConsensusPort consensusReader,
                              ConsensusWritePort consensusWriter) {
        this.client = client;
        this.stockInfoIndex = stockInfoIndex;
        this.consensusReader = consensusReader;
        this.consensusWriter = consensusWriter;
    }

    /** 采单只股票的一致预期快照（当天日期落盘）。已实现幂等——重复采集只是多一条同日记录。 */
    public boolean collect(String code) {
        try {
            var eps = client.fetchConsensus(code);
            if (eps.isEmpty()) return false;
            var records = eps.stream()
                .map(e -> new ConsensusRecord(
                    e.fiscalYear(), e.analystCount(),
                    e.epsAvg() != null ? e.epsAvg().doubleValue() : null,
                    e.forwardPE() != null ? e.forwardPE().doubleValue() : null,
                    e.peg() != null ? e.peg().doubleValue() : null))
                .toList();
            consensusWriter.append(code, LocalDate.now(), records);
            return true;
        } catch (Exception e) {
            LOG.debug("consensus collect failed for {}: {}", code, e.getMessage());
            return false;
        }
    }

    /**
     * 采集全市场一致预期，跳过 {@code staleDays} 天内已采过的股票。
     *
     * @return 实际采集（写盘）的股票数
     */
    public int collectStale(int staleDays) {
        stockInfoIndex.ensureLoaded();
        var codes = stockInfoIndex.allCnCodes();
        return collect(codes, staleDays);
    }

    /** 指定股票集合的 stale 采集（回填/测试用）。 */
    public int collect(List<String> codes, int staleDays) {
        if (codes == null || codes.isEmpty()) return 0;
        LOG.info("ConsensusCollector: {} stocks, staleDays={}", codes.size(), staleDays);
        var collected = new AtomicInteger();
        int consecutiveErrors = 0;
        int skipped = 0;
        for (String code : codes) {
            if (staleDays > 0) {
                var last = consensusReader.latestDate(code);
                if (last.isPresent() && !last.get().isBefore(LocalDate.now().minusDays(staleDays))) {
                    skipped++;
                    continue;
                }
            }
            boolean ok = collect(code);
            if (ok) {
                collected.incrementAndGet();
                consecutiveErrors = 0;
            } else {
                consecutiveErrors++;
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.error("ConsensusCollector: {} consecutive failures, aborting", consecutiveErrors);
                    break;
                }
            }
            sleep();
        }
        LOG.info("ConsensusCollector done: collected={}, skipped={}/{}",
            collected.get(), skipped, codes.size());
        return collected.get();
    }

    private static void sleep() {
        try { Thread.sleep(API_DELAY_MS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
