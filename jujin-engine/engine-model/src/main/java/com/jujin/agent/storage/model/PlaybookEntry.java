package com.jujin.agent.storage.model;

import java.time.LocalDateTime;

/**
 * 一条「心法」条目 —— 候选 → 验证 → 激活 → 退役。
 *
 * <p>2026-11-10 从 {@code PlaybookStore} 的嵌套 record 提升为值类型：它要被
 * {@code PlaybookLifecyclePort} 用作出参，而端口不能引用实现类的嵌套类型
 * （契约面会依赖实现面，守卫会拦）。
 */
public record PlaybookEntry(String id, String role, String sliceKey, String stance,
                    String finding, String rule,
                    int evidenceSamples, int evidenceHits, Double evidenceAvgRet,
                    String caseIds, String status, int version, String verifyNote,
                    Integer holdoutSamples, Double holdoutHitRate,
                    LocalDateTime createdAt, LocalDateTime verifiedAt,
                    LocalDateTime activatedAt) {
    /** 是否可以作为 prompt 里的"经验"出现（只有 active）。 */
    public boolean injectable() { return "active".equals(status); }
}
