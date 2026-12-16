package com.jujin.agent.ledger.port;

import com.jujin.agent.ledger.model.LedgerModels;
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

    List<LedgerModels.PendingRole> pendingRoleVerdicts(String accountId, LocalDate before, int limit);

    /** 某条诊断下的待判角色（按 diagnosis_id 精确取，不再被全库固定窗口饿死）。 */
    List<LedgerModels.PendingRole> pendingRoleVerdictsForDiagnosis(
        String accountId, String diagnosisId, LocalDate before);

    void backfillRoleVerdict(String accountId, String diagnosisId, String role,
                             int horizon, Double ret, Boolean directionHit,
                             Double score, String verdict, LedgerModels.RoleContext ctx);

    List<LedgerModels.RoleSample> roleSamples(String accountId, String role, String stance);

    /** 按情境切片过滤角色样本（slice=pos/trend/vol，bucket=high/low/...）；时间外检验必须用同一口径。 */
    List<LedgerModels.RoleSample> roleSamples(String accountId, String role, String stance,
                                              String slice, String bucket);

    List<LedgerModels.RoleStats> roleStats(String accountId);

    List<LedgerModels.RoleStats> roleStats(String accountId, String slice);

    void recordNode(String accountId, NodeRun run);

    List<NodeRun> slowestNodes(String accountId, LocalDate asOf, String market,
                               String ticker, String style, int limit);

    java.util.Optional<LedgerModels.RunKey> latestRun(String accountId, String ticker);

    List<LedgerModels.NodeCost> avgNodeCost(String accountId, int limit);

    int runCount(String accountId);

    void recordDecision(String accountId, String diagnosisId, Decision d);

    void recordDecisions(String accountId, String source, List<LedgerModels.RecordedDecision> batch);

    void recordDecision(String accountId, String diagnosisId, Decision d, String source);

    /** 带质量/覆盖度标记的写入；失败诊断保留审计但不进胜率。 */
    void recordDecision(String accountId, String diagnosisId, Decision d, String source,
                        String quality, Integer coverage, String qualityReason);

    List<LedgerModels.PendingDecision> pendingBackfill(String accountId, LocalDate before, int limit);

    void backfillDecision(String accountId, String diagnosisId, int horizonDays,
                          Double ret, Double excess, Double mae);

    List<LedgerModels.LedgerRow> backfilledDecisions(String accountId, int limit);

    /** 按来源读取已回填决策；source 为 null = 全部。 */
    List<LedgerModels.LedgerRow> backfilledDecisions(String accountId, String source, int limit);

    void recordInvalidationKinds(String accountId, String invalidationJson);

    List<LedgerModels.KindCount> invalidationKinds(String accountId);

    List<LedgerModels.KindCount> invalidationKindsAll(String[] accountIds);

    int backfilledCount(String accountId);

    int decisionCount(String accountId);
}
