package com.jujin.agent.quant.precompute;

import java.util.List;
import java.util.Map;

/**
 * 预计算就绪报告 —— 哪些因子能算、哪些会因数据缺口被跳过。
 *
 * <p>顶层 public：数据运维工具与 /api/precompute/readiness 都要读它，
 * 而探针本身是内部实现。
 */
public record PrecomputeReadinessReport(boolean ready, List<String> issues,
                                        Map<String, Boolean> readyFactors,
                                        Map<String, Boolean> skippedFactors) {}
