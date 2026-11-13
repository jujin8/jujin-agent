package com.jujin.agent.ledger;

import com.jujin.agent.storage.port.AttributionPort;
import com.jujin.agent.storage.port.Decision;
import com.jujin.agent.storage.port.DecisionHistoryPort;
import com.jujin.agent.storage.port.NodeRun;
import com.jujin.agent.storage.port.RoleOpinion;

import java.time.LocalDate;
import java.util.List;

/** 归因/决策账本的完整端口（写 + 回填 + 统计）；实现可换 SQLite/Postgres。 */
public interface AttributionStorePort extends AttributionPort, DecisionHistoryPort {

    void recordRoleOpinions(String accountId, String diagnosisId, RoleOpinion o);

    List<AttributionStore.PendingRole> pendingRoleVerdicts(String accountId, LocalDate before, int limit);

    void backfillRoleVerdict(String accountId, String diagnosisId, String role,
                             int horizon, Double ret, Boolean directionHit,
                             Double score, String verdict, AttributionStore.RoleContext ctx);

    List<AttributionStore.RoleSample> roleSamples(String accountId, String role, String stance);

    List<AttributionStore.RoleStats> roleStats(String accountId);

    List<AttributionStore.RoleStats> roleStats(String accountId, String slice);

    void recordNode(String accountId, NodeRun run);

    List<NodeRun> slowestNodes(String accountId, LocalDate asOf, String market,
                               String ticker, String style, int limit);

    java.util.Optional<AttributionStore.RunKey> latestRun(String accountId, String ticker);

    List<AttributionStore.NodeCost> avgNodeCost(String accountId, int limit);

    int runCount(String accountId);

    void recordDecision(String accountId, String diagnosisId, Decision d);

    void recordDecisions(String accountId, String source, List<AttributionStore.RecordedDecision> batch);

    void recordDecision(String accountId, String diagnosisId, Decision d, String source);

    /** 带质量/覆盖度标记的写入；失败诊断保留审计但不进胜率。 */
    void recordDecision(String accountId, String diagnosisId, Decision d, String source,
                        String quality, Integer coverage, String qualityReason);

    List<AttributionStore.PendingDecision> pendingBackfill(String accountId, LocalDate before, int limit);

    void backfillDecision(String accountId, String diagnosisId, int horizonDays,
                          Double ret, Double excess, Double mae);

    List<AttributionStore.LedgerRow> backfilledDecisions(String accountId, int limit);

    /** 按来源读取已回填决策；source 为 null = 全部。 */
    List<AttributionStore.LedgerRow> backfilledDecisions(String accountId, String source, int limit);

    void recordInvalidationKinds(String accountId, String invalidationJson);

    List<AttributionStore.KindCount> invalidationKinds(String accountId);

    List<AttributionStore.KindCount> invalidationKindsAll(String[] accountIds);

    int backfilledCount(String accountId);

    int decisionCount(String accountId);
}
