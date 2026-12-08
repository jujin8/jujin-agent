package com.jujin.agent.http.dto;

import java.util.List;

/**
 * `GET /api/search` 的响应 DTO —— DTO 是唯一构造点，handler 不再拼 Map。
 *
 * @param exchange / @param board / @param area 在"只有基础索引、没有核心档案"时为空，
 *        因此声明为可空（契约里是可选字段）。旧实现是"缺字段就不放"，JSON 里没有键；
 *        换成 record 后键恒在、值为 null —— 对消费方等价（取不到就是空），
 *        契约也因此能写清"这三个字段可能没有"。
 */
public final class SearchViews {

    private SearchViews() {}

    /** 一条命中：代码/名称/市场恒有，其余来自核心档案。 */
    public record Hit(String code, String name, String market,
                      String exchange, String board, String area) {}

    /** 搜索响应：回显查询词与命中条数，便于调用方直接展示。 */
    public record Response(String query, int count, List<Hit> results) {

        public Response {
            results = results == null ? List.of() : List.copyOf(results);
        }
    }
}
