package com.jujin.agent.storage.port;

/**
 * 判责账本写入端口 —— 诊断跑完把"当时的结论"记下来，供事后回填与统计。
 *
 * <p>只暴露写：读那侧（回填、统计、复盘）是在仓库外的批处理里做的，
 * 分析师路径没有读账本的需要，也不该有。
 */
public interface AttributionPort {

    /** 记录一次决策（同 diagnosisId 幂等）。 */
    void recordDecision(String accountId, String diagnosisId, Decision d);

    /** 记录各角色当时的观点（用于事后判责）。 */
    void recordRoleOpinions(String accountId, String diagnosisId, RoleOpinion o);

    /** 记录一次诊断里出现的失效条件种类（只计数，不存内容）。 */
    void recordInvalidationKinds(String accountId, String invalidationJson);

    /** 记录一次节点执行（重跑幂等：同一 节点/日期/股票 覆盖）。 */
    void recordNode(String accountId, NodeRun run);
}
