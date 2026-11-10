package com.jujin.agent.quant.contract;

/**
 * "后台重活占着 CPU 吗" —— 批量评分与回测抢同一台机器的算力。
 *
 * <h2>为什么是端口</h2>
 * 评分（`score`，层次 3）不该认识回测（`backtest`，层次 5）—— 那是反向依赖，
 * 由 `check-packages.sh` ② 当场拦下（2026-11-11 真的拦到过一次）。
 * 但"回测在跑就让路"这条纪律属于量化域自己，不该退回调度器。
 *
 * <p>所以把需要的那**一个问题**提成端口：评分只问"现在忙不忙"，实现由装配层给
 * （它同时知道回测与评分，正是唯一该知道两者的地方）。
 */
@FunctionalInterface
public interface BacktestLoadPort {

    /** 有回测在跑？ */
    boolean backtestRunning();

    /** 永远空闲（无回测引擎的场景：CLI/单测）。 */
    static BacktestLoadPort idle() {
        return () -> false;
    }
}
