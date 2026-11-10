package com.jujin.agent.storage;

import java.time.LocalDate;

/**
 * 按日期键控的 JSONL 缓存行（日期 + 内容）。
 *
 * <p>供预计算一次性加载某股票全部行后，在内存中按日期二分截断，
 * 替代 {@code NewsCache/FundFlowCache.query(code, asOf)} 的逐次全文件重读 + 逐行 JSON 解析。
 */
public record DatedLine(LocalDate date, String content) {}
