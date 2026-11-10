package com.jujin.agent.web.handler;

import com.jujin.agent.analyst.profile.PmProfile;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * `GET /api/pm/{style}` —— **一个 PM 的履历**：身份 + 判断史。
 *
 * <p>为什么值得单独一个接口：素材本来都在（{@code InvestStyleProfile} 是"它是谁"，
 * {@code decision_ledger} 是"它做过什么"），但没有人以"这位 PM 说过什么、后来怎样"的视角
 * 把它们拼起来。每次复盘都得自己 join，口径还未必一致。
 *
 * <p><b>口径必须随数据一起返回</b>（{@code notes}）：未回填的不进胜率、
 * 方向样本少于 10 条不给百分比。这几个数字被用来判断"准不准"，
 * 单独把 3 条样本的 100% 摆出去就是误导。
 */
public final class PmHandlers {

    private PmHandlers() { }

    public static final class Dossier implements RouteHandler {
        private final PmProfile profiles;
        private final com.jujin.agent.data.AccountStore accounts;

        @Inject
        public Dossier(PmProfile profiles, com.jujin.agent.data.AccountStore accounts) {
            this.profiles = profiles;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            String style = ctx.pathVar("style").orElse("");
            int limit = ctx.queryParam("limit").map(Integer::parseInt).orElse(20);
            String accountId = ctx.queryParam("account").orElse(accounts.currentId());

            var d = profiles.dossier(accountId, style, limit);
            var p = d.profile();

            var out = new LinkedHashMap<String, Object>();
            out.put("account", accountId);

            var who = new LinkedHashMap<String, Object>();
            who.put("id", p.id());
            who.put("label", p.label());
            who.put("patron", p.patron());
            who.put("coreBelief", p.coreBelief());
            who.put("decisionFrame", p.decisionFrame());
            who.put("adviceStyle", p.adviceStyle());
            who.put("risk", Map.of(
                "maxPositionPct", p.risk().maxPositionPct(),
                "maxDrawdownPct", p.risk().maxDrawdownPct(),
                "stopLossTolerancePct", p.risk().stopLossTolerancePct()));
            who.put("horizon", p.time().defaultHorizon());
            out.put("profile", who);

            var timeline = new ArrayList<Map<String, Object>>();
            for (var r : d.timeline()) {
                var m = new LinkedHashMap<String, Object>();
                m.put("asOf", r.asOf() == null ? null : r.asOf().toString());
                m.put("ticker", r.ticker());
                m.put("market", r.market());
                m.put("decision", r.decision());
                m.put("position", r.position());
                m.put("confidence", r.confidence());
                m.put("strategy", r.strategy());
                // 未回填就明确写 null 而不是 0 —— 下游才不会把它当"零收益"算进平均
                m.put("horizonDays", r.horizonDays());
                m.put("retAtHorizon", r.retAtHorizon());
                m.put("excessAtHorizon", r.excessAtHorizon());
                m.put("mae", r.mae());
                m.put("backfilled", r.backfilled());
                timeline.add(m);
            }
            out.put("timeline", timeline);

            var s = d.summary();
            var sum = new LinkedHashMap<String, Object>();
            sum.put("total", s.total());
            sum.put("backfilled", s.backfilled());
            sum.put("byAction", s.byAction());
            sum.put("avgReturn", s.avgReturn());
            sum.put("hitRate", s.hitRate());
            sum.put("verdict", s.verdict());
            out.put("summary", sum);

            // 口径随数据一起回（见类注释）：这是"别把 3 次全对当 100% 能打"的唯一防线
            out.put("notes", java.util.List.of(
                "未回填的判断不进胜率：诊断当天不可能知道未来收益，把空值当 0 会低估近期判断",
                "胜率按方向算：看涨看正收益、看跌看负收益；HOLD 没有可证伪方向，不计入",
                "方向样本少于 " + PmProfile.MIN_SAMPLES_FOR_HIT_RATE + " 条不给百分比"));

            ctx.sendJson(200, out);
        }
    }
}
