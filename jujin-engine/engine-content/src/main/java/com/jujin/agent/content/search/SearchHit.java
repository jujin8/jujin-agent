package com.jujin.agent.content.search;

import java.time.Instant;

/**
 * 一条外部搜索结果。
 *
 * @param title       标题
 * @param url         落地页
 * @param snippet     摘要（provider 给的原文片段，**不是**我们生成的）
 * @param publishedAt 发布时间（provider 给了才有；不知道就是 null，不要编）
 * @param score       相关性（provider 口径不一，只用于同一次结果内排序，不跨 provider 比较）
 */
public record SearchHit(String title, String url, String snippet, Instant publishedAt, Double score) {

    public static SearchHit of(String title, String url, String snippet) {
        return new SearchHit(title, url, snippet, null, null);
    }
}
