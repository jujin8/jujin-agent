package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * 公司公告 —— 新鲜度与**近期条目**。
 *
 * <p>2026-11-10 补 `recent`：收盘简报的"近 2 日公告"原来直接注入 {@code PayloadStore}
 * 并自己拼表名 `announcements`、自己解析 JSON。那不是"端口不够用"，是端口只服务了
 * 体检消费者（{@code latestDate}），忘了取数消费者。
 *
 * <p>注意本端口只给**已入本地库**的公告；在线取数（巨潮/东财）由 market 的客户端负责 ——
 * 简报的"在线优先、本地回退"是消费方自己的策略，端口不掺和。
 */
public interface AnnouncementPort {

    /** 该股最近一条公告的日期。 */
    Optional<LocalDate> latestDate(String code);

    default Optional<LocalDate> earliestDate(String code) { return Optional.empty(); }

    /**
     * 某股在 [since, asOf] 区间内的公告，按日期升序。
     *
     * @return 解析失败的行跳过（不编造、不中断）
     */
    List<Item> recent(String code, LocalDate since, LocalDate asOf);

    /** 一条公告（结构化：简报要按日期排序与展示）。 */
    record Item(LocalDate date, String title, String type) {}
}
