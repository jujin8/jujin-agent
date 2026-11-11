package com.jujin.agent.storage.evidence;

import java.util.Map;

/**
 * 一次取用的请求。
 *
 * @param text       关键词（KEYWORD/FETCH 用）
 * @param structured 结构化参数（STRUCTURED 用，如 code/topic；FETCH 时是站点配方参数）
 * @param limit      期望条数（source 可以少给）
 */
public record EvidenceQuery(String text, Map<String, String> structured, int limit) {

    public EvidenceQuery {
        structured = structured == null ? Map.of() : Map.copyOf(structured);
    }

    public static EvidenceQuery keywords(String text, int limit) {
        return new EvidenceQuery(text, Map.of(), limit);
    }

    public static EvidenceQuery structured(Map<String, String> args) {
        return new EvidenceQuery(null, args, 0);
    }
}
