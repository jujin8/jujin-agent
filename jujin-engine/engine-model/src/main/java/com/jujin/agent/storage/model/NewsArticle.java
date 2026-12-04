package com.jujin.agent.storage.model;

import java.time.LocalDate;

/**
 * 新闻文章数据载体 — 从 NewsClient 提取，消除 data-store → data-client 横向依赖。
 */
public record NewsArticle(
    String title,
    String summary,
    String source,
    LocalDate date,
    String url
) {}
