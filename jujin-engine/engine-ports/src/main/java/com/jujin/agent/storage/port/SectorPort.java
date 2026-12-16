package com.jujin.agent.storage.port;

import com.jujin.agent.storage.model.SectorDay;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 板块快照的读取端口 —— 新鲜度体检 + 取一段板块序列。
 *
 * <p>2026-11-10 补：原来只有 {@code latestDate}，而管理端点要的是"某板块一段时间的走势"，
 * 于是它绕过端口直接注入 {@code SectorCache}。这不是"端口不够用"，是**端口只建了一半** ——
 * 只服务了体检消费者，忘了取数消费者。
 */
public interface SectorPort {

    /** 某个来源/板块类型的最新快照日期。 */
    Optional<LocalDate> latestDate(String source, String type);

    /** 某来源/板块类型在时间窗内的日序列（按日期升序，最早在前）。 */
    List<SectorDay> query(String source, String type, LocalDate from, LocalDate to);

    /** 现有 source/type 组合（板块热度预计算用）。 */
    List<String[]> distinctSources();

    /** 快照签名（行数@最新日期）；用于判断热缓存是否需要整体失效。 */
    String signature();
}
