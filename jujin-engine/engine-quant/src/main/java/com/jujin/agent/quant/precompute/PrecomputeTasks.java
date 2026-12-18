package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.MarketTime;

import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;

/**
 * 预计算的**任务定义** —— 从 `app.scheduler.ScheduledTasks` 搬回量化域。
 *
 * <p>两步的语义都属量化：日常增量 `sync()` 只在 L1/L2 日期边界有缺口时补；
 * 周末全量按 120 天窗口重算。调度器只该决定"什么时候叫它"，不该知道
 * "增量还是全量、窗口多长"。
 */
public final class PrecomputeTasks {

    private static final Logger LOG = LoggerFactory.getLogger(PrecomputeTasks.class);

    private final FactorPrecomputeService precompute;

    @Inject
    public PrecomputeTasks(FactorPrecomputeService precompute) {
        this.precompute = precompute;
    }

    /**
     * 增量对齐：L1 数据采集完成后调用。
     *
     * <p>factor 口径过期（迁移后）时 {@link FactorPrecomputeService#sync()} 会自行转全量；
     * 已在跑则跳过，不会重复启动。
     *
     * @return 人读结果（{@code synced from→to} / {@code skipped: …}）
     */
    public String sync() {
        if (precompute.durableSubmissions()) {
            var plan = precompute.planSync();
            if (!plan.run()) {
                LOG.debug("[precompute] sync skipped: {}", plan.message());
                return "skipped: " + plan.message();
            }
            if ("all".equals(plan.mode())) {
                precompute.submitAll("system", plan.from(), plan.to());
            } else {
                precompute.submitIncremental("system", plan.from(), plan.to());
            }
            LOG.info("[precompute] sync queued durable: {} {} → {}",
                plan.mode(), plan.from(), plan.to());
            return "queued " + plan.mode() + " " + plan.from() + " → " + plan.to();
        }
        var r = precompute.sync();
        if (r.synced()) {
            LOG.info("[precompute] synced: {} → {}", r.from(), r.to());
            return "synced " + r.from() + " → " + r.to();
        }
        LOG.debug("[precompute] sync skipped: {}", r.message());
        return "skipped: " + r.message();
    }

    /** 全量重算（周任务）：提交 durable job，实际执行交给 host runner（当前 cloud 未注册 precompute handler）。 */
    public void all(int days) {
        LocalDate to = MarketTime.today();
        precompute.submitAll("system", to.minusDays(days), to);
    }
}
