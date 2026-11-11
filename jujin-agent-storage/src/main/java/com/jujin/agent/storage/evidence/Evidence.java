package com.jujin.agent.storage.evidence;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 一条证据 —— 进入模型的最小单元。
 *
 * @param sourceId  哪个源给的（"web:search:deepseek" / "local:docs"）
 * @param uri       出处（URL 或文档 id）—— 报告可复核、模型可引用
 * @param text      已清洗的正文/摘要
 * @param dated     内容自身日期（不知道就是 null，**不编**）
 * @param fetchedAt 我们什么时候拿到的（判断"这条是不是旧的"）
 */
public record Evidence(
    /** 本次诊断内唯一的证据编号（"E1"），由 {@link EvidenceLedger} 分配；未编号时为 null。 */
    String id,
    String sourceId, String title, String uri, String text,
    LocalDate dated, Instant fetchedAt, Double score, String authority,
    boolean truncated, String note) {

    /** source 产出证据时还不知道编号 —— 账本分配前一律为 null。 */
    public Evidence(String sourceId, String title, String uri, String text,
                    LocalDate dated, Instant fetchedAt, Double score, String authority,
                    boolean truncated, String note) {
        this(null, sourceId, title, uri, text, dated, fetchedAt, score, authority,
            truncated, note);
    }

    public Evidence {
        text = text == null ? "" : text;
        title = title == null || title.isBlank() ? uri : title;
    }

    /** 带上账本分配的编号（record 不可变，返回副本）。 */
    public Evidence withId(String newId) {
        return new Evidence(newId, sourceId, title, uri, text, dated, fetchedAt, score,
            authority, truncated, note);
    }

    /** 证据自身日期是否晚于截止日 —— 回测/历史模式下必须丢弃。 */
    public boolean after(LocalDate asOf) {
        return asOf != null && dated != null && dated.isAfter(asOf);
    }
}
