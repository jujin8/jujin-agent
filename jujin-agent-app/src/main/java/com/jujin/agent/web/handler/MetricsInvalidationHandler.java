package com.jujin.agent.web.handler;

import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.ledger.AttributionStorePort;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * `GET /api/metrics/invalidation` —— 失效条件的**种类分布**。
 *
 * <p><b>它要回答的唯一问题</b>：PM 给的失效条件里，有多少是**机器可自动判定**的
 * （`price_below` / `price_above` / `metric` 带数值阈值，能直接比对），
 * 多少是**需要语义判断**的（`event`：读新闻/财报才判得出）。
 *
 * <p><b>为什么先只建机制、不建消费方</b>：这个比例决定后续走哪条路 ——
 * 高就建静态预警（`AlertsAbility` 一条阈值规则），低就让 agent 定期复查。
 * 在只有个位数样本时先建三条自动化路径，等于为未知比例下注。
 *
 * <p>**跨账户只合计种类与次数，不含任何条件内容** —— 统计意义不需要内容。
 */
public final class MetricsInvalidationHandler implements RouteHandler {

    /** 可自动判定的种类（带数值阈值）。`event` 不在其中。 */
    private static final Set<String> AUTOMATABLE = Set.of("price_below", "price_above", "metric");

    private final AttributionStorePort ledger;
    private final com.jujin.agent.web.support.RequestAccounts requestAccounts;

    @Inject
    public MetricsInvalidationHandler(AttributionStorePort ledger,
                                      com.jujin.agent.web.support.RequestAccounts requestAccounts) {
        this.ledger = ledger;
        this.requestAccounts = requestAccounts;
    }

    @Override
    public void handle(HttpExchange ctx) throws Exception {
        // 只统计当前请求账户；跨账户合计由运维/管理员接口另做。
        var kinds = ledger.invalidationKindsAll(new String[]{requestAccounts.id()});

        long total = kinds.stream().mapToLong(AttributionStore.KindCount::n).sum();
        long automatable = kinds.stream()
            .filter(k -> AUTOMATABLE.contains(k.kind()))
            .mapToLong(AttributionStore.KindCount::n).sum();

        var m = new LinkedHashMap<String, Object>();
        m.put("conditions", total);
        m.put("byKind", kinds.stream().map(k -> {
            var x = new LinkedHashMap<String, Object>();
            x.put("kind", k.kind());
            x.put("n", k.n());
            x.put("automatable", AUTOMATABLE.contains(k.kind()));
            return x;
        }).toList());
        m.put("automatable", automatable);
        // -1 = 还没有样本（不是 0%）
        m.put("automatableRatio", total == 0 ? -1.0 : (double) automatable / total);
        m.put("sampleSufficient", total >= 50);
        m.put("note", List.of(
            "automatableRatio = price_below/price_above/metric 占全部失效条件的比例（带数值阈值→可自动比对）",
            "event 类型需要语义判断（读新闻/财报），不能直接变成阈值预警",
            "样本 <50 条时只作参考：这个比例是用来决定「建静态预警还是让 agent 定期复查」的",
            "只统计当前请求账户的种类与次数，不含条件内容"));
        ctx.sendJson(200, m);
    }
}
