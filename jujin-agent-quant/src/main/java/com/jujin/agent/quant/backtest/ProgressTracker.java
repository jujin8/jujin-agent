package com.jujin.agent.quant.backtest;

/**
 * 回测进度跟踪 — 支持实时查询回测运行状态。
 *
 * <p>默认实现 {@link #defaultTracker()} 基于 ConcurrentHashMap，
 * 测试时可注入 mock 避免静态状态污染。
 */
public interface ProgressTracker {

    /** 获取当前进度，不存在时返回 running=false 的进度。 */
    BacktestEngine.BacktestProgress get(String runId);

    /** 初始化一次回测的进度追踪。返回 8 字符唯一 runId。 */
    default String init(String strategyId, int totalDays) {
        String runId = java.util.UUID.randomUUID().toString().substring(0, 8);
        update(runId, 0, strategyId, totalDays, "");
        return runId;
    }

    /** 更新进度。 */
    default void update(String runId, int day, String strategyId, int totalDays, String date) {
        put(runId, new BacktestEngine.BacktestProgress(true, strategyId, day, totalDays, date));
    }

    /** 完成时移除。 */
    default void finish(String runId) { remove(runId); }

    /** 失败时短暂保留供查询， 5 分钟后自动清除。 */
    default void fail(String runId, String error) {
        put(runId, new BacktestEngine.BacktestProgress(false, "", 0, 0, "ERROR: " + error));
        // 延迟清除，避免失败条目永久堆积
        Thread.ofVirtual().start(() -> {
            try { Thread.sleep(300_000); } catch (InterruptedException e) { return; }
            remove(runId);
        });
    }

    /** 是否有任何进行中的任务。 */
    default boolean hasActive() { return false; }

    /** 底层写入。 */
    void put(String runId, BacktestEngine.BacktestProgress progress);
    void remove(String runId);

    /** ConcurrentHashMap 实现的默认进度跟踪器。 */
    static ProgressTracker defaultTracker() {
        var map = new java.util.concurrent.ConcurrentHashMap<String, BacktestEngine.BacktestProgress>();
        return new ProgressTracker() {
            @Override public BacktestEngine.BacktestProgress get(String runId) {
                return map.getOrDefault(runId, new BacktestEngine.BacktestProgress(false, "", 0, 0, ""));
            }
            @Override public void put(String runId, BacktestEngine.BacktestProgress progress) {
                map.put(runId, progress);
            }
            @Override public void remove(String runId) {
                map.remove(runId);
            }
            @Override public boolean hasActive() {
                return map.values().stream().anyMatch(BacktestEngine.BacktestProgress::running);
            }
        };
    }
}
