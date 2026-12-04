package com.jujin.agent.quant.precompute;

/**
 * 预计算进度快照 —— 对外（/api/precompute/status、工具）可见的唯一形状。
 *
 * <p>为什么是顶层 public：它是跨模块契约（app 的 handler 要读字段），
 * 而产出它的 tracker 是实现细节。
 *
 * @param running     是否正在运行
 * @param phase       idle / market-ctx / factors / tech / done
 * @param totalStocks 本批股票总数
 * @param doneStocks  已完成股票数
 * @param pct         完成百分比（0–100）
 */
public record PrecomputeProgress(boolean running, String phase,
                                 int totalStocks, int doneStocks,
                                 int pct) {}
