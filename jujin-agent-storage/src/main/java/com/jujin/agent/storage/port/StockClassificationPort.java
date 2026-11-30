package com.jujin.agent.storage.port;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 股票分类（行业/概念）查询端口 —— 给"按板块找股票"和"有哪些板块"用。
 *
 * <p>逐个股票的行业/概念来自行情富化（EastMoney/Fuyao），本端口只回答
 * 全市场层面的反向问题：某个行业/概念有哪些成员、有哪些行业/概念、名称匹配到谁。
 * 它**不触发网络**：数据来自已落盘的 {@code stock_info.jsonl}。
 *
 * <p>为什么要有端口：筛选工具只关心"哪个 code 属于这个板块"，不关心分类存在
 * JSONL 还是表里；换存储（以后落 reference.db）不该改工具。
 */
public interface StockClassificationPort {

    enum Kind {
        INDUSTRY("行业"),
        CONCEPT("概念");

        private final String label;

        Kind(String label) { this.label = label; }

        public String label() { return label; }
    }

    /** 分类成员。name 来自股票目录，industry 是主行业（概念筛选时也能看到）。 */
    record Member(String code, String name, String industry) {}

    /** 板块目录项：名称 + 成员数。 */
    record Sector(String name, int count) {}

    /** 分类数据是否为空（未富化/未加载）。 */
    boolean isEmpty();

    /** 有分类的股票数。 */
    int size();

    /** 全部板块，按成员数降序、名称升序。 */
    List<Sector> sectors(Kind kind);

    /** 名称包含 query 的板块，按成员数降序；query 为空表示全部。 */
    List<Sector> search(Kind kind, String query, int limit);

    /**
     * 匹配板块成员：先精确匹配板块名；没有精确命中时按名称包含匹配并取并集。
     * 结果按代码升序；没有匹配返回空列表。
     */
    List<Member> match(Kind kind, String query);

    /** {@link #match} 的代码集合形态（筛选器用）。 */
    Set<String> codes(Kind kind, String query);

    /** 个股的行业/概念归属；没有分类返回 empty。 */
    Optional<Member> of(String code);
}
