package com.jujin.agent.storage.port;

import java.time.LocalDate;

/** 一次决策（策略 + 方向 + 仓位 + 置信度），账本按 diagnosisId 幂等写入。 */
public record Decision(LocalDate asOf, String market, String ticker, String style,
                       String strategy, String decision, int position, Double confidence) {}
