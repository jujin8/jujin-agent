package com.jujin.agent.quant.score;

import com.jujin.agent.quant.contract.BacktestLoadPort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 批量评分的**任务定义** —— 从 `app.scheduler.ScheduledTasks.batch` 搬回量化域。
 *
 * <p>"在跑回测就让路"这条规则属于量化域自己的资源纪律（回测与批量评分抢 CPU），
 * 让排在 app 的调度方法里，换个入口（CLI/worker）就没有这条纪律了。
 * 但评分（层次 3）不能直接认识回测（层次 5）—— 那是反向依赖，所以只问一个端口。
 */
public final class BatchScoringTask {

    private static final Logger LOG = LoggerFactory.getLogger(BatchScoringTask.class);

    private final BacktestLoadPort backtests;
    private final BatchScoringService scoring;

    @Inject
    public BatchScoringTask(BacktestLoadPort backtests, BatchScoringService scoring) {
        this.backtests = backtests;
        this.scoring = scoring;
    }

    /**
     * 跑一轮批量评分。
     *
     * @return 人读结果（{@code skipped: ...} 或 {@code scored N stocks}）
     */
    public String run() {
        if (backtests.backtestRunning()) {
            LOG.info("[batch] skipped — backtest in progress");
            return "skipped: backtest in progress";
        }
        if (scoring.isRunning()) {
            return "skipped: previous batch still running";
        }
        // 走统一 durable submission：local 回退后台线程，cloud 入 cloud_run_job
        // 由 CloudWorker 的 BatchCloudJobHandler 执行。调度循环只负责提交。
        var result = scoring.submit("system");
        return "submitted batch " + result.date();
    }
}
