package com.jujin.agent.storage.model;

import java.time.LocalDate;

/**
 * 公告数据载体 — 从 CninfoClient 提取，消除 data-store → data-client 横向依赖。
 */
public record Announcement(
    String id,
    String secCode,
    String secName,
    String title,
    String typeName,
    LocalDate date,
    String pdfUrl
) {}
