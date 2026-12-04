package com.jujin.agent.storage.evidence;

import java.util.List;

/** 一次取用的结果：证据 + 结局分类 + 人话说明。 */
public record EvidenceResult(List<Evidence> items, EvidenceStatus status, String note) {

    public EvidenceResult {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public static EvidenceResult ok(List<Evidence> items) {
        return new EvidenceResult(items, items.isEmpty() ? EvidenceStatus.EMPTY : EvidenceStatus.OK, null);
    }

    public static EvidenceResult empty(String note) {
        return new EvidenceResult(List.of(), EvidenceStatus.EMPTY, note);
    }

    public static EvidenceResult notConfigured(String note) {
        return new EvidenceResult(List.of(), EvidenceStatus.NOT_CONFIGURED, note);
    }

    public static EvidenceResult failed(EvidenceStatus status, String note) {
        return new EvidenceResult(List.of(), status, note);
    }

    /** 有可用证据（OK 且非空）。 */
    public boolean usable() {
        return status == EvidenceStatus.OK && !items.isEmpty();
    }
}
