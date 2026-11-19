package com.jujin.agent.storage.evidence;

import com.jujin.agent.storage.Market;

import java.time.LocalDate;

/**
 * 一次取用的上下文：谁在问、哪只票、截止到哪天、为什么问。
 *
 * @param asOf 回测/历史模式的截止日（实时模式 null）。**前视防护在这里生效**：
 *             任何 source 返回的、日期晚于它的证据都会被网关丢弃。
 */
public record EvidenceScope(String accountId, Market market, LocalDate asOf, String purpose) {

    public static EvidenceScope live(Market market, String purpose) {
        return new EvidenceScope(null, market, null, purpose);
    }

    /** 带账户的实时取用（工具路径）。accountId 可为 null/blank，等同于无账户。 */
    public static EvidenceScope forAccount(String accountId, Market market, String purpose) {
        String id = accountId == null || accountId.isBlank() ? null : accountId;
        return new EvidenceScope(id, market, null, purpose);
    }
}
