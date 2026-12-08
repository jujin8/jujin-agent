package com.jujin.agent.http.handlers.profile;

import com.jujin.agent.assess.profile.PmProfile;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;


import static com.jujin.agent.http.support.ApiSupport.badRequest;

/**
 * `GET /api/pm/{style}` —— **一个 PM 的履历**：身份 + 判断史。
 *
 * <p>为什么值得单独一个接口：素材本来都在（{@code InvestStyle} 是"它是谁"，
 * {@code decision_ledger} 是"它做过什么"），但没有人以"这位 PM 说过什么、后来怎样"的视角
 * 把它们拼起来。每次复盘都得自己 join，口径还未必一致。
 *
 * <p><b>口径必须随数据一起返回</b>（{@code notes}）：未回填的不进胜率、
 * 方向样本少于 10 条不给百分比。这几个数字被用来判断"准不准"，
 * 单独把 3 条样本的 100% 摆出去就是误导。
 */
public final class PmHandlers {

    /** 一页最多展示多少条时间线（统计不受它限制）。 */
    private static final int DISPLAY_MAX_ROWS = 500;

    private PmHandlers() { }

    public static final class Dossier implements RouteHandler {
        private final PmProfile profiles;
        private final com.jujin.agent.http.support.RequestAccounts requestAccounts;

        @Inject
        public Dossier(PmProfile profiles, com.jujin.agent.http.support.RequestAccounts requestAccounts) {
            this.profiles = profiles;
            this.requestAccounts = requestAccounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            String style = ctx.pathVar("style").orElse("");
            // limit 只约束**时间线展示**；校准/效果/样本外一律用全量。
            // 规则：非法/非正 → 默认条数；超出 → 封顶。展示上限是**本层**的概念，
            // 不该写进 data 层的端口契约（那是"一页"而不是"一次读取"）。
            int limit = displayLimit(com.jujin.agent.http.support.ApiSupport.intParam(ctx, "limit",
                com.jujin.agent.storage.port.DecisionHistoryPort.DEFAULT_ROWS));
            requestAccounts.requireSame(ctx.queryParam("account").orElse(null), "account");
            String accountId = requestAccounts.id();

            // 来源：默认只看真实诊断（回测判断没有自评置信度，不能混进校准）。
            // **非法值直接 400**：原来是原样透传，写错一个词就得到"这个 PM 没有历史"的空档案，
            // 看起来像正常结果 —— 这种静默失败最难查。
            String source = ctx.queryParam("source").orElse(PmProfile.SOURCE_DIAGNOSIS);
            if (!PmProfile.SOURCES.contains(source)) {
                throw badRequest("source 只能是 " + PmProfile.SOURCES + "，收到: " + source);
            }
            var d = profiles.dossier(accountId, style, source, limit);
            var p = d.style();

            var profile = new com.jujin.agent.http.dto.PmViews.Profile(
                p.id(), p.label(), p.patron(), p.coreBelief(), p.decisionFrame(), p.adviceStyle(),
                new com.jujin.agent.http.dto.PmViews.Risk(
                    p.risk().maxPositionPct(), p.risk().maxDrawdownPct(),
                    p.risk().stopLossTolerancePct()),
                p.time().defaultHorizon());

            var timeline = d.timeline().stream()
                .map(r -> new com.jujin.agent.http.dto.PmViews.TimelineRow(
                    r.asOf() == null ? null : r.asOf().toString(),
                    r.ticker(), r.market(), r.decision(), r.position(), r.confidence(),
                    // 校准后的置信度：账本原值不动，这里只是读取时的视图；
                    // 没有自评置信度就没有"校准后"可言 —— 不能拿 0.5 冒充
                    r.confidence() == null || r.confidence() <= 0
                        ? null : d.calibration().calibrate(r.confidence()),
                    r.strategy(), r.quality(), r.coverage(),
                    // 未回填就明确写 null 而不是 0 —— 下游才不会把它当"零收益"算进平均
                    r.horizonDays(), r.retAtHorizon(), r.excessAtHorizon(), r.mae(),
                    r.backfilled()))
                .toList();

            var calibration = new com.jujin.agent.http.dto.PmViews.Calibration(
                d.calibration().applicable(), d.calibration().samples(),
                d.calibration().verdict(),
                d.calibration().buckets().stream().filter(b -> b.samples() > 0)
                    .map(b -> new com.jujin.agent.http.dto.PmViews.Bucket(
                        b.label(), b.samples(), b.hits(), b.hitRate()))
                    .toList());

            var oos = d.outOfSample();
            var effect = d.effect();
            var s = d.summary();

            ctx.sendJson(200, new com.jujin.agent.http.dto.PmViews.Dossier(
                accountId, source, profile, timeline, calibration,
                selection(oos), selection(effect),
                new com.jujin.agent.http.dto.PmViews.Summary(
                    s.total(), s.backfilled(), s.excluded(), s.qualityCounts(),
                    s.unknownConfidence(), s.byAction(), s.avgReturn(), s.hitRate(), s.verdict()),
                // 口径随数据一起回（见类注释）：这是"别把 3 次全对当 100% 能打"的唯一防线
                java.util.List.of(
                    "未回填的判断不进胜率：诊断当天不可能知道未来收益，把空值当 0 会低估近期判断",
                    "胜率按方向算：看涨看正收益、看跌看负收益；HOLD 没有可证伪方向，不计入",
                    "质量不可用（FAILED/DEGRADED/UNKNOWN）的判断已排除，不参与胜率与校准",
                    "confidence=0 视为未知置信度：参与方向胜率，但不参与平均置信度与校准",
                    "方向样本少于 " + PmProfile.MIN_SAMPLES_FOR_HIT_RATE + " 条不给百分比",
                    "校准后的置信度是读取时的视图：账本里的原值不动（那是当时说了什么的事实）",
                    "整体平移不改变排序，所以「胜率变化」看的是按校准分筛出的那批准不准",
                    "calibrationEffect 是**样本内**（同一批数据拟合又评估），几乎必然好看；"
                        + "calibrationOutOfSample 才是证据")));
        }
    }

    /** 样本内/外筛段效果 → DTO（两者字段相同，结论不同）。 */
    private static com.jujin.agent.http.dto.PmViews.SelectionComparison selection(
            com.jujin.agent.judgment.ConfidenceCalibrator.SelectionComparison c) {
        return new com.jujin.agent.http.dto.PmViews.SelectionComparison(
            c.threshold(), c.rawSelected(), c.rawHitRate(),
            c.calibratedSelected(), c.calibratedHitRate(), c.verdict());
    }

    /** 展示条数：非法/非正 → 端口默认；超出 → 封顶（"一页"的上限是 web 层的事）。 */
    private static int displayLimit(int requested) {
        if (requested <= 0) return com.jujin.agent.storage.port.DecisionHistoryPort.DEFAULT_ROWS;
        return Math.min(requested, DISPLAY_MAX_ROWS);
    }
}
