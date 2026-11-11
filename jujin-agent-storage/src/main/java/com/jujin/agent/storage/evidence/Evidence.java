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
    String sourceId, String title, String uri, String text,
    LocalDate dated, Instant fetchedAt, Double score, String authority,
    boolean truncated, String note) {

    public Evidence {
        text = text == null ? "" : text;
        title = title == null || title.isBlank() ? uri : title;
    }

    /** 证据自身日期是否晚于截止日 —— 回测/历史模式下必须丢弃。 */
    public boolean after(LocalDate asOf) {
        return asOf != null && dated != null && dated.isAfter(asOf);
    }
}
