package com.jujin.agent.ledger.model;

import com.jujin.agent.storage.port.Decision;

import java.time.LocalDate;

/** 决策账本/归因的跨模块纯模型。 */
public final class LedgerModels {

    private LedgerModels() {}

    public record PendingRole(String diagnosisId, String role, LocalDate asOf,
                              String market, String ticker, String stance) {}

    public record RoleContext(Double posPct, Double trend20, Double mktTrend20, Double vol20) {
        public static final RoleContext EMPTY = new RoleContext(null, null, null, null);
    }

    public record RoleSample(String diagnosisId, LocalDate asOf, double ret, boolean hit) {}

    public record RoleStats(String role, String stance, String kind, int samples, int hits,
                            double hitRate, double avgRet, boolean sufficient) {}

    public record RunKey(LocalDate asOf, String market, String ticker, String style) {}

    public record NodeCost(String node, String label, double avgMs, long runs, long failures) {}

    public record RecordedDecision(String diagnosisId, Decision decision) {}

    public record PendingDecision(String diagnosisId, LocalDate asOf, String market,
                                  String ticker, String strategy, String decision,
                                  int position, Double confidence, Integer horizonDays,
                                  String quality, Integer coverage) {}

    public record LedgerRow(String diagnosisId, LocalDate asOf, String market, String ticker,
                            String strategy, String decision, int position, Double confidence,
                            int horizonDays, Double ret, Double excess, Double mae,
                            String quality, Integer coverage, String source) {}

    public record KindCount(String kind, long n) {}
}
