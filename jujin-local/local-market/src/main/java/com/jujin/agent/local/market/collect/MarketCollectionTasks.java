package com.jujin.agent.local.market.collect;

import com.jujin.agent.market.collect.ConsensusCollector;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 盘后采集的**任务定义** —— 从 `app.scheduler.ScheduledTasks` 搬回行情域。
 *
 * <h2>为什么定义要住在域里</h2>
 * 这些步骤（指数 → 全市场 K 线 → 漂移重采 → 板块 → 两融 → 估值）之间的**先后关系是行情知识**：
 * 指数要先于因子预计算、两融与估值都是日频盘后、漂移重采是"除权后前复权整体过期"的兜底。
 * 把这些写成 app 里的一个大方法，等于让"什么时候跑"和"跑什么"绑在一起 —— 换个入口
 * （CLI 子命令、独立 worker）就得把这段再抄一遍。
 *
 * <p>app 侧现在只留下**顺序与进度**（那属于触发），本类只回答"每一步做什么、返回多少"。
 * 每个方法都返回受影响的行/条数，便于调用方记一条可核对的日志。
 */
public final class MarketCollectionTasks implements com.jujin.agent.market.port.MarketCollectionPort {

    private static final Logger LOG = LoggerFactory.getLogger(MarketCollectionTasks.class);

    private final DataCollector data;
    private final SectorCollector sectors;
    private final MarginCollector margin;
    private final ValuationCollector valuation;
    private final ConsensusCollector consensus;

    @Inject
    public MarketCollectionTasks(DataCollector data, SectorCollector sectors,
                                 MarginCollector margin, ValuationCollector valuation,
                                 ConsensusCollector consensus) {
        this.data = data;
        this.sectors = sectors;
        this.margin = margin;
        this.valuation = valuation;
        this.consensus = consensus;
    }

    /** 市场上下文指数（REL_MOMENTUM / bullRelax 的基准，须先于因子预计算）。 */
    public int indexes() {
        return data.collectIndexes();
    }

    /** 全市场增量 K 线（只补最新交易日缺口）。 */
    public int staleKlines() {
        return data.collectAllIfStale(1);
    }

    /** 复权基准失效检测：前复权数据除权后整体过期，定向重采失效股。 */
    public int driftedRecollect() {
        return data.collectDrifted();
    }

    /** 全市场**全量**重采（周任务：兜底 drift 检测漏报的小比例分红/跳空）。 */
    public int fullRecollect() {
        return data.collectAll();
    }

    /** 一致预期按周补采（7 天 stale）—— 盈利预测随研报发布调整，周级节奏。 */
    public int consensusStale(int days) {
        return consensus.collectStale(days);
    }

    /** 板块快照。 */
    public int sectors() {
        return sectors.collectAll();
    }

    /** 两融（日频盘后；北向停披后资金面少数仍有信息量的维度）。 */
    public int margin() {
        return margin.collectAllIfStale();
    }

    /** 估值历史（日频 PE/PB）—— 分位因子的数据前提，越早开始积越有历史。 */
    public int valuation() {
        return valuation.collectAllIfStale();
    }
}
