package com.jujin.agent.web.handler;

import com.jujin.agent.analyst.core.DebateConvergence;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * `GET /api/metrics/debate` —— 辩论收敛度。
 *
 * <p>回答"六个辩论节点是在产生分歧，还是在把同一段话写两遍"。
 * `bullBearSim` 越高越说明多空没分歧；`roundDriftSim` 越高越说明多轮无用。
 *
 * <p>两个阈值只作参考，不设自动动作：**要不要砍辩论是产品判断，不该由指标自动决定**。
 */
public final class MetricsDebateHandler implements RouteHandler {

    @Override
    public void handle(HttpContext ctx) throws Exception {
        var s = DebateConvergence.snapshot();
        var m = new LinkedHashMap<String, Object>();
        m.put("rounds", s.rounds());
        m.put("avgBullBearSim", s.avgBullBearSim());
        m.put("avgRoundDriftSim", s.avgRoundDriftSim());
        // 分开给：多空辩论与风险辩论是两套东西，混着看会得出错误结论
        m.put("debate", Map.of(
            "sim", s.avgOf(com.jujin.agent.analyst.core.DebateConvergence.Round.KIND_DEBATE, false),
            "drift", s.avgOf(com.jujin.agent.analyst.core.DebateConvergence.Round.KIND_DEBATE, true)));
        m.put("risk", Map.of(
            "sim", s.avgOf(com.jujin.agent.analyst.core.DebateConvergence.Round.KIND_RISK, false),
            "drift", s.avgOf(com.jujin.agent.analyst.core.DebateConvergence.Round.KIND_RISK, true)));
        m.put("rounds", s.rounds());
        m.put("detail", s.detail().stream().map(r -> {
            var x = new LinkedHashMap<String, Object>();
            x.put("code", r.code());
            x.put("round", r.round());
            x.put("bullBearSim", r.bullBearSim());
            x.put("roundDriftSim", r.roundDriftSim());
            x.put("kind", r.kind());
            return x;
        }).toList());
        m.put("note", List.of(
            "bullBearSim 高 = 多空论据高度重合 = 没分歧（辩论在白花钱）",
            "roundDriftSim 高 = 与上一轮几乎一样 = 多轮没有推进",
            "相似度是中文二元组 Jaccard：衡量措辞重合，不是语义等价"));
        ctx.sendJson(200, m);
    }
}
