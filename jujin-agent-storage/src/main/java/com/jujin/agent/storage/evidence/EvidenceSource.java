package com.jujin.agent.storage.evidence;

import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;

/**
 * 一个"能取到证据"的东西 —— web 搜索、抓页、本地语料、行情库、记忆都实现它。
 *
 * <p>设计约束见 {@code docs/information-acquisition-design.md}：
 * 来源只有两类（{@link SourceKind}），RAG 是 {@link RetrievalMode#VECTOR} 的一种取用方式。
 */
public interface EvidenceSource {

    /** 稳定标识，出现在证据里与日志里（"web:search:deepseek"）。 */
    String id();

    SourceKind kind();

    RetrievalMode mode();

    /** 交给审批闸（NETWORK 会被无人值守策略放行，WRITE 会被拒）。 */
    Sensitivity sensitivity();

    CostTier cost();

    /** 可用性：不可用时必须给原因，不许静默。 */
    Readiness readiness();

    EvidenceResult retrieve(EvidenceQuery query, EvidenceScope scope);

    /** 可用性 + 不可用的原因。 */
    record Readiness(boolean ready, String note) {
        public static Readiness yes() { return new Readiness(true, null); }
        public static Readiness no(String note) { return new Readiness(false, note); }
    }
}
